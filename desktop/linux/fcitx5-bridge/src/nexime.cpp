#include "nexime.h"

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstring>
#include <sys/mman.h>
#include <sys/socket.h>
#include <unistd.h>
#include <utility>
#include <vector>

#include <fcitx-utils/capabilityflags.h>
#include <fcitx-utils/keysym.h>
#include <fcitx/inputcontextmanager.h>

#include "input-method-unstable-v2-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "xdg-output-unstable-v1-client-protocol.h"

namespace fcitx {

namespace {

constexpr size_t kMaxContextChars = 96;
constexpr int kProbeSurfaceWidth = 4096;
constexpr const char kHexDigits[] = "0123456789abcdef";
constexpr const char kUtf8Replacement[] = "\xEF\xBF\xBD";
constexpr const char kConfigPath[] = "conf/nexime.conf";

bool isContByte(unsigned char b) { return (b & 0xC0) == 0x80; }

std::vector<std::string> splitUtf8(const std::string &s) {
    std::vector<std::string> out;
    const size_t n = s.size();
    size_t i = 0;
    while (i < n) {
        const unsigned char b0 = static_cast<unsigned char>(s[i]);
        if (b0 < 0x80) {
            out.push_back(s.substr(i, 1));
            ++i;
            continue;
        }
        if (b0 >= 0xC2 && b0 <= 0xDF) {
            if (i + 1 < n && isContByte(static_cast<unsigned char>(s[i + 1]))) {
                out.push_back(s.substr(i, 2));
                i += 2;
                continue;
            }
            out.emplace_back(kUtf8Replacement);
            ++i;
            continue;
        }
        if (b0 >= 0xE0 && b0 <= 0xEF) {
            if (i + 1 < n) {
                const unsigned char b1 = static_cast<unsigned char>(s[i + 1]);
                const bool validB1 =
                    (b0 == 0xE0) ? (b1 >= 0xA0 && b1 <= 0xBF)
                    : (b0 == 0xED) ? (b1 >= 0x80 && b1 <= 0x9F)
                                   : isContByte(b1);
                if (validB1) {
                    if (i + 2 < n &&
                        isContByte(static_cast<unsigned char>(s[i + 2]))) {
                        out.push_back(s.substr(i, 3));
                        i += 3;
                        continue;
                    }
                    out.emplace_back(kUtf8Replacement);
                    i += 2;
                    continue;
                }
            }
            out.emplace_back(kUtf8Replacement);
            ++i;
            continue;
        }
        if (b0 >= 0xF0 && b0 <= 0xF4) {
            if (i + 1 < n) {
                const unsigned char b1 = static_cast<unsigned char>(s[i + 1]);
                const bool validB1 =
                    (b0 == 0xF0) ? (b1 >= 0x90 && b1 <= 0xBF)
                    : (b0 == 0xF4) ? (b1 >= 0x80 && b1 <= 0x8F)
                                   : isContByte(b1);
                if (validB1) {
                    if (i + 2 < n &&
                        isContByte(static_cast<unsigned char>(s[i + 2]))) {
                        if (i + 3 < n &&
                            isContByte(static_cast<unsigned char>(s[i + 3]))) {
                            out.push_back(s.substr(i, 4));
                            i += 4;
                            continue;
                        }
                        out.emplace_back(kUtf8Replacement);
                        i += 3;
                        continue;
                    }
                    out.emplace_back(kUtf8Replacement);
                    i += 2;
                    continue;
                }
            }
            out.emplace_back(kUtf8Replacement);
            ++i;
            continue;
        }
        out.emplace_back(kUtf8Replacement);
        ++i;
    }
    return out;
}

std::string joinUtf8Tail(const std::vector<std::string> &chars, size_t maxChars) {
    const size_t start = (chars.size() > maxChars) ? (chars.size() - maxChars) : 0;
    std::string out;
    for (size_t i = start; i < chars.size(); ++i) {
        out += chars[i];
    }
    return out;
}

std::string utf8Tail(const std::string &s, size_t maxChars) {
    auto chars = splitUtf8(s);
    return joinUtf8Tail(chars, maxChars);
}

void utf8PopBack(std::string &s) {
    if (s.empty()) {
        return;
    }
    size_t pos = s.size() - 1;
    size_t contCount = 0;
    while (pos > 0 && contCount < 3 &&
           (static_cast<unsigned char>(s[pos]) & 0xC0) == 0x80) {
        --pos;
        ++contCount;
    }
    if (contCount > 0 &&
        (static_cast<unsigned char>(s[pos]) & 0xC0) != 0xC0) {
        s.pop_back();
        return;
    }
    s.erase(pos);
}

std::string mergeSurroundingAndRolling(const std::vector<std::string> &beforeChars,
                                       const std::vector<std::string> &rollingChars,
                                       size_t maxChars) {
    if (beforeChars.empty()) {
        return joinUtf8Tail(rollingChars, maxChars);
    }
    if (rollingChars.empty()) {
        return joinUtf8Tail(beforeChars, maxChars);
    }

    if (rollingChars.size() >= beforeChars.size() &&
        std::equal(beforeChars.begin(), beforeChars.end(),
                   rollingChars.end() - static_cast<std::ptrdiff_t>(beforeChars.size()))) {
        return joinUtf8Tail(rollingChars, maxChars);
    }

    if (beforeChars.size() >= rollingChars.size() &&
        std::equal(rollingChars.begin(), rollingChars.end(),
                   beforeChars.end() - static_cast<std::ptrdiff_t>(rollingChars.size()))) {
        return joinUtf8Tail(beforeChars, maxChars);
    }

    const size_t maxOverlap = std::min(rollingChars.size(), beforeChars.size());
    for (size_t overlap = maxOverlap; overlap >= 2; --overlap) {
        if (std::equal(rollingChars.end() - static_cast<std::ptrdiff_t>(overlap),
                       rollingChars.end(), beforeChars.begin())) {
            std::vector<std::string> merged;
            merged.reserve(rollingChars.size() - overlap + beforeChars.size());
            merged.insert(merged.end(), rollingChars.begin(),
                          rollingChars.end() - static_cast<std::ptrdiff_t>(overlap));
            merged.insert(merged.end(), beforeChars.begin(), beforeChars.end());
            return joinUtf8Tail(merged, maxChars);
        }
    }

    return joinUtf8Tail(beforeChars, maxChars);
}

#ifdef NEXIME_HAVE_WAYLAND_CURSOR_PROBE
wl_proxy *extractValidatedImV2Proxy(wayland::ZwpInputMethodV2 *imV2) {
    if (!imV2) {
        return nullptr;
    }
    wl_proxy *rawPtr = nullptr;
    std::memcpy(&rawPtr, reinterpret_cast<const unsigned char *>(imV2) + 0x80,
                sizeof(rawPtr));
    if (!rawPtr) {
        return nullptr;
    }
    const auto addr = reinterpret_cast<uintptr_t>(rawPtr);
    if (addr < 4096u || (addr % alignof(void *)) != 0) {
        return nullptr;
    }
#if UINTPTR_MAX > 0xFFFFFFFFu
    if ((addr >> 56) != 0) {
        return nullptr;
    }
#endif
    if (wl_proxy_get_user_data(rawPtr) != static_cast<void *>(imV2)) {
        return nullptr;
    }
    const char *cls = wl_proxy_get_class(rawPtr);
    if (!cls || std::strcmp(cls, "zwp_input_method_v2") != 0) {
        return nullptr;
    }
    if (!wl_proxy_get_display(rawPtr) || wl_proxy_get_id(rawPtr) == 0) {
        return nullptr;
    }
    return rawPtr;
}
#endif

} // namespace

struct WaylandOutputInfo {
    WaylandConnProbe *owner = nullptr;
    uint32_t global_name = 0;
    uint32_t wl_output_version = 1;
    wl_output *output = nullptr;
    zxdg_output_v1 *xdg_output = nullptr;
    std::string name;
    int32_t logical_w = 0;
    int32_t logical_h = 0;
    int32_t mode_w = 0;
    int32_t mode_h = 0;
    int32_t scale = 1;

    int32_t effectiveLogicalW() const {
        if (logical_w > 0) {
            return logical_w;
        }
        if (mode_w > 0) {
            return std::max<int32_t>(1, mode_w / std::max<int32_t>(1, scale));
        }
        return 1920;
    }

    int32_t effectiveLogicalH() const {
        if (logical_h > 0) {
            return logical_h;
        }
        if (mode_h > 0) {
            return std::max<int32_t>(1, mode_h / std::max<int32_t>(1, scale));
        }
        return 1080;
    }
};

struct WaylandConnProbe {
    std::string conn_name;
    wl_display *display = nullptr;
    wl_event_queue *queue = nullptr;
    wl_display *wrapped_display = nullptr;
    wl_registry *registry = nullptr;

    wl_compositor *compositor = nullptr;
    wl_shm *shm = nullptr;
    wp_viewporter *viewporter = nullptr;
    zxdg_output_manager_v1 *xdg_output_mgr = nullptr;

    std::unordered_map<uint32_t, std::unique_ptr<WaylandOutputInfo>> outputs;
    wl_output *entered_output = nullptr;

    wl_buffer *shm_buf = nullptr;
    wl_surface *surf = nullptr;
    wp_viewport *viewport = nullptr;
    zwp_input_popup_surface_v2 *popup = nullptr;
    wl_proxy *bound_im_proxy = nullptr;
    uint32_t bound_im_id = 0;

    bool globals_synced = false;
    bool got_rect = false;
    int32_t rect_x = 0;
    int32_t rect_y = 0;
    int32_t rect_w = 0;
    int32_t rect_h = 24;

    WaylandConnProbe(std::string name, wl_display *dpy)
        : conn_name(std::move(name)), display(dpy) {
        if (!display) {
            return;
        }
        queue = wl_display_create_queue(display);
        if (!queue) {
            return;
        }
        wrapped_display =
            static_cast<wl_display *>(wl_proxy_create_wrapper(display));
        if (!wrapped_display) {
            wl_event_queue_destroy(queue);
            queue = nullptr;
            return;
        }
        wl_proxy_set_queue(reinterpret_cast<wl_proxy *>(wrapped_display), queue);
        registry = wl_display_get_registry(wrapped_display);
        if (registry) {
            wl_registry_add_listener(registry, &kRegistryListener, this);
            wl_display_flush(display);
        }
    }

    ~WaylandConnProbe() {
        destroyPopupObjects();
        if (shm_buf) {
            wl_buffer_destroy(shm_buf);
            shm_buf = nullptr;
        }
        for (auto &[_, info] : outputs) {
            if (info->xdg_output) {
                zxdg_output_v1_destroy(info->xdg_output);
                info->xdg_output = nullptr;
            }
            if (info->output) {
                if (info->wl_output_version >= WL_OUTPUT_RELEASE_SINCE_VERSION) {
                    wl_output_release(info->output);
                } else {
                    wl_output_destroy(info->output);
                }
                info->output = nullptr;
            }
        }
        outputs.clear();
        if (xdg_output_mgr) {
            zxdg_output_manager_v1_destroy(xdg_output_mgr);
            xdg_output_mgr = nullptr;
        }
        if (viewporter) {
            wp_viewporter_destroy(viewporter);
            viewporter = nullptr;
        }
        if (shm) {
            wl_shm_destroy(shm);
            shm = nullptr;
        }
        if (compositor) {
            wl_compositor_destroy(compositor);
            compositor = nullptr;
        }
        if (registry) {
            wl_registry_destroy(registry);
            registry = nullptr;
        }
        if (wrapped_display) {
            wl_proxy_wrapper_destroy(wrapped_display);
            wrapped_display = nullptr;
        }
        if (queue) {
            wl_event_queue_destroy(queue);
            queue = nullptr;
        }
    }

    void destroyPopupObjects() {
        if (popup) {
            zwp_input_popup_surface_v2_destroy(popup);
            popup = nullptr;
        }
        if (viewport) {
            wp_viewport_destroy(viewport);
            viewport = nullptr;
        }
        if (surf) {
            wl_surface_destroy(surf);
            surf = nullptr;
        }
        bound_im_proxy = nullptr;
        bound_im_id = 0;
        entered_output = nullptr;
    }

    bool roundtripQueue(int timeoutMs = 15) {
        if (!display || !queue || !wrapped_display) {
            return false;
        }
        bool done = false;
        wl_callback *cb = wl_display_sync(wrapped_display);
        if (!cb) {
            return false;
        }
        static const wl_callback_listener kSyncListener = {
            [](void *data, wl_callback *callback, uint32_t) {
                *static_cast<bool *>(data) = true;
                wl_callback_destroy(callback);
            },
        };
        wl_callback_add_listener(cb, &kSyncListener, &done);
        if (wl_display_flush(display) < 0 && errno != EAGAIN) {
            wl_callback_destroy(cb);
            return false;
        }

        const auto deadline =
            std::chrono::steady_clock::now() +
            std::chrono::milliseconds(std::max(1, timeoutMs));
        while (!done) {
            const auto nowTp = std::chrono::steady_clock::now();
            if (nowTp >= deadline) {
                wl_callback_destroy(cb);
                return false;
            }
#ifdef NEXIME_HAVE_WAYLAND_CURSOR_PROBE
            const auto remNs =
                std::chrono::duration_cast<std::chrono::nanoseconds>(deadline -
                                                                     nowTp)
                    .count();
            timespec ts{};
            ts.tv_sec = static_cast<time_t>(remNs / 1000000000LL);
            ts.tv_nsec = static_cast<long>(remNs % 1000000000LL);

            int ret = wl_display_dispatch_queue_timeout(display, queue, &ts);
#else
            int ret = -1;
#endif
            if (ret < 0 && errno == EINTR) {
                continue;
            }
            if (ret <= 0 && !done) {
                wl_callback_destroy(cb);
                return false;
            }
        }
        return true;
    }

    bool ensureShmBuffer() {
        if (shm_buf) {
            return true;
        }
        if (!shm) {
            return false;
        }
        int fd = memfd_create("nexime-im-probe", MFD_CLOEXEC);
        if (fd < 0) {
            return false;
        }
        if (ftruncate(fd, 4) != 0) {
            close(fd);
            return false;
        }
        void *ptr = mmap(nullptr, 4, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (ptr != MAP_FAILED) {
            std::memset(ptr, 0, 4);
            munmap(ptr, 4);
        }
        wl_shm_pool *pool = wl_shm_create_pool(shm, fd, 4);
        close(fd);
        if (!pool) {
            return false;
        }
        shm_buf = wl_shm_pool_create_buffer(pool, 0, 1, 1, 4,
                                            WL_SHM_FORMAT_ARGB8888);
        wl_shm_pool_destroy(pool);
        return shm_buf != nullptr;
    }

    bool ensurePopupBound(wl_proxy *imProxy) {
        if (!imProxy || !compositor || !viewporter || !ensureShmBuffer()) {
            return false;
        }
        const uint32_t imId = wl_proxy_get_id(imProxy);
        if (imId == 0) {
            return false;
        }
        if (popup && surf && viewport && bound_im_proxy == imProxy &&
            bound_im_id == imId) {
            return true;
        }

        destroyPopupObjects();

        surf = wl_compositor_create_surface(compositor);
        if (!surf) {
            return false;
        }
        wl_surface_add_listener(surf, &kSurfaceListener, this);

        viewport = wp_viewporter_get_viewport(viewporter, surf);
        if (!viewport) {
            destroyPopupObjects();
            return false;
        }

        auto *imWrapper = static_cast<zwp_input_method_v2 *>(
            wl_proxy_create_wrapper(imProxy));
        if (!imWrapper) {
            destroyPopupObjects();
            return false;
        }
        wl_proxy_set_queue(reinterpret_cast<wl_proxy *>(imWrapper), queue);
        popup = zwp_input_method_v2_get_input_popup_surface(imWrapper, surf);
        wl_proxy_wrapper_destroy(imWrapper);
        if (!popup) {
            destroyPopupObjects();
            return false;
        }

        zwp_input_popup_surface_v2_add_listener(popup, &kPopupListener, this);
        bound_im_proxy = imProxy;
        bound_im_id = imId;
        return true;
    }

    const WaylandOutputInfo *activeOutputInfo() const {
        if (entered_output) {
            for (const auto &[_, info] : outputs) {
                if (info->output == entered_output) {
                    return info.get();
                }
            }
        }
        for (const auto &[_, info] : outputs) {
            if (info->effectiveLogicalW() > 0 && info->effectiveLogicalH() > 0) {
                return info.get();
            }
        }
        return nullptr;
    }

    bool probeOnce(int popW, int popH, bool attachBuf) {
        got_rect = false;
        if (attachBuf) {
            wl_surface_attach(surf, shm_buf, 0, 0);
        }
        wp_viewport_set_destination(viewport, popW, popH);
        wl_surface_commit(surf);
        return roundtripQueue(15) && got_rect;
    }

    void unmapNow() {
        if (surf && display) {
            wl_surface_attach(surf, nullptr, 0, 0);
            wl_surface_commit(surf);
            wl_display_flush(display);
        }
    }

    std::optional<ProbedWaylandCursor> probe(wl_proxy *imProxy,
                                             NeximeState *state,
                                             bool forceBinarySearch) {
        if (!display || !queue || !imProxy || !state) {
            return std::nullopt;
        }

        wl_display_dispatch_queue_pending(display, queue);
        if (!globals_synced) {
            if (!roundtripQueue(20)) {
                return std::nullopt;
            }
            (void)roundtripQueue(20);
            globals_synced = true;
        }

        if (!ensurePopupBound(imProxy)) {
            return std::nullopt;
        }

        struct UnmapGuard {
            WaylandConnProbe *self;
            ~UnmapGuard() { self->unmapNow(); }
        } guard{this};

        int maxKnownMonW = 1920;
        for (const auto &[_, info] : outputs) {
            maxKnownMonW = std::max<int>(maxKnownMonW, info->effectiveLogicalW());
        }
        int probeW = std::max(kProbeSurfaceWidth, maxKnownMonW + 64);

        if (!probeOnce(probeW, 1, true)) {
            destroyPopupObjects();
            return std::nullopt;
        }

        const WaylandOutputInfo *outInfo = activeOutputInfo();
        const int monLogicalW = outInfo ? outInfo->effectiveLogicalW() : 1920;
        const int monLogicalH =
            std::max<int>(1, outInfo ? outInfo->effectiveLogicalH() : 1080);
        const std::string outputName = outInfo ? outInfo->name : std::string{};

        if (monLogicalW >= probeW) {
            probeW = monLogicalW + 64;
            if (!probeOnce(probeW, 1, false)) {
                destroyPopupObjects();
                return std::nullopt;
            }
        }

        const bool needBinarySearch =
            forceBinarySearch || !state->has_cached_bottom_y_ ||
            state->cached_monitor_ != outputName;

        int bottomY = state->cached_bottom_y_;
        if (needBinarySearch) {
            bool searchOk = true;
            int lo = 1;
            if (rect_y > 0) {
                lo = 1;
            } else {
                lo = 2;
                int hi = monLogicalH + 1;
                while (lo < hi) {
                    const int mid = lo + (hi - lo) / 2;
                    if (!probeOnce(probeW, mid, false)) {
                        searchOk = false;
                        break;
                    }
                    if (rect_y > 0) {
                        hi = mid;
                    } else {
                        lo = mid + 1;
                    }
                }
            }
            if (searchOk) {
                bottomY = std::clamp(monLogicalH - lo + 1, 0, monLogicalH);
                state->cached_bottom_y_ = bottomY;
                state->cached_monitor_ = outputName;
                state->has_cached_bottom_y_ = true;
            } else if (!state->has_cached_bottom_y_ ||
                       state->cached_monitor_ != outputName) {
                return std::nullopt;
            }
        }

        const int localCursorX = std::clamp(
            static_cast<int>(rect_x) + monLogicalW - probeW, 0, monLogicalW);
        const int cursorW = std::max(0, static_cast<int>(rect_w));
        const int cursorH = rect_h > 0 ? static_cast<int>(rect_h) : 24;
        const int localCursorY = std::max(0, bottomY - cursorH);

        ProbedWaylandCursor res{
            localCursorX, localCursorY, cursorW, cursorH, outputName,
        };
        state->last_wayland_cursor_ = res;
        return res;
    }

    void bindXdgOutput(WaylandOutputInfo &info) {
        if (!xdg_output_mgr || !info.output || info.xdg_output) {
            return;
        }
        info.xdg_output =
            zxdg_output_manager_v1_get_xdg_output(xdg_output_mgr, info.output);
        if (info.xdg_output) {
            zxdg_output_v1_add_listener(info.xdg_output, &kXdgOutputListener,
                                        &info);
        }
    }

    static const wl_registry_listener kRegistryListener;
    static const wl_output_listener kOutputListener;
    static const zxdg_output_v1_listener kXdgOutputListener;
    static const wl_surface_listener kSurfaceListener;
    static const zwp_input_popup_surface_v2_listener kPopupListener;
};

const wl_registry_listener WaylandConnProbe::kRegistryListener = {
    [](void *data, wl_registry *reg, uint32_t name, const char *interface,
       uint32_t version) {
        auto *self = static_cast<WaylandConnProbe *>(data);
        if (std::strcmp(interface, wl_compositor_interface.name) == 0) {
            if (!self->compositor) {
                self->compositor = static_cast<wl_compositor *>(
                    wl_registry_bind(reg, name, &wl_compositor_interface,
                                     std::min<uint32_t>(version, 4u)));
            }
        } else if (std::strcmp(interface, wl_shm_interface.name) == 0) {
            if (!self->shm) {
                self->shm = static_cast<wl_shm *>(
                    wl_registry_bind(reg, name, &wl_shm_interface, 1u));
            }
        } else if (std::strcmp(interface, wp_viewporter_interface.name) == 0) {
            if (!self->viewporter) {
                self->viewporter = static_cast<wp_viewporter *>(
                    wl_registry_bind(reg, name, &wp_viewporter_interface, 1u));
            }
        } else if (std::strcmp(interface,
                               zxdg_output_manager_v1_interface.name) == 0) {
            if (!self->xdg_output_mgr) {
                self->xdg_output_mgr = static_cast<zxdg_output_manager_v1 *>(
                    wl_registry_bind(reg, name,
                                     &zxdg_output_manager_v1_interface,
                                     std::min<uint32_t>(version, 3u)));
                for (auto &[_, info] : self->outputs) {
                    self->bindXdgOutput(*info);
                }
            }
        } else if (std::strcmp(interface, wl_output_interface.name) == 0) {
            const uint32_t ver = std::min<uint32_t>(version, 4u);
            auto info = std::make_unique<WaylandOutputInfo>();
            info->owner = self;
            info->global_name = name;
            info->wl_output_version = ver;
            info->output = static_cast<wl_output *>(
                wl_registry_bind(reg, name, &wl_output_interface, ver));
            if (info->output) {
                wl_output_add_listener(info->output, &kOutputListener,
                                       info.get());
                self->bindXdgOutput(*info);
                self->outputs[name] = std::move(info);
            }
        }
    },
    [](void *data, wl_registry *, uint32_t name) {
        auto *self = static_cast<WaylandConnProbe *>(data);
        auto it = self->outputs.find(name);
        if (it != self->outputs.end()) {
            if (self->entered_output == it->second->output) {
                self->entered_output = nullptr;
            }
            if (it->second->xdg_output) {
                zxdg_output_v1_destroy(it->second->xdg_output);
            }
            if (it->second->output) {
                if (it->second->wl_output_version >=
                    WL_OUTPUT_RELEASE_SINCE_VERSION) {
                    wl_output_release(it->second->output);
                } else {
                    wl_output_destroy(it->second->output);
                }
            }
            self->outputs.erase(it);
        }
    },
};

const wl_output_listener WaylandConnProbe::kOutputListener = {
    [](void *, wl_output *, int32_t, int32_t, int32_t, int32_t, int32_t,
       const char *, const char *, int32_t) {},
    [](void *data, wl_output *, uint32_t flags, int32_t width, int32_t height,
       int32_t) {
        if (flags & WL_OUTPUT_MODE_CURRENT) {
            auto *info = static_cast<WaylandOutputInfo *>(data);
            info->mode_w = width;
            info->mode_h = height;
        }
    },
    [](void *, wl_output *) {},
    [](void *data, wl_output *, int32_t factor) {
        auto *info = static_cast<WaylandOutputInfo *>(data);
        if (factor > 0) {
            info->scale = factor;
        }
    },
    [](void *data, wl_output *, const char *name) {
        auto *info = static_cast<WaylandOutputInfo *>(data);
        if (name && *name) {
            info->name = name;
        }
    },
    [](void *, wl_output *, const char *) {},
};

const zxdg_output_v1_listener WaylandConnProbe::kXdgOutputListener = {
    [](void *, zxdg_output_v1 *, int32_t, int32_t) {},
    [](void *data, zxdg_output_v1 *, int32_t width, int32_t height) {
        auto *info = static_cast<WaylandOutputInfo *>(data);
        if (width > 0 && height > 0) {
            info->logical_w = width;
            info->logical_h = height;
        }
    },
    [](void *, zxdg_output_v1 *) {},
    [](void *data, zxdg_output_v1 *, const char *name) {
        auto *info = static_cast<WaylandOutputInfo *>(data);
        if (info->name.empty() && name && *name) {
            info->name = name;
        }
    },
    [](void *, zxdg_output_v1 *, const char *) {},
};

const wl_surface_listener WaylandConnProbe::kSurfaceListener = {
    [](void *data, wl_surface *, wl_output *output) {
        auto *self = static_cast<WaylandConnProbe *>(data);
        for (const auto &[_, info] : self->outputs) {
            if (info->output == output) {
                self->entered_output = output;
                break;
            }
        }
    },
    [](void *data, wl_surface *, wl_output *output) {
        auto *self = static_cast<WaylandConnProbe *>(data);
        if (self->entered_output == output) {
            self->entered_output = nullptr;
        }
    },
#ifdef WL_SURFACE_PREFERRED_BUFFER_SCALE_SINCE_VERSION
    [](void *, wl_surface *, int32_t) {},
    [](void *, wl_surface *, uint32_t) {},
#endif
};

const zwp_input_popup_surface_v2_listener WaylandConnProbe::kPopupListener = {
    [](void *data, zwp_input_popup_surface_v2 *, int32_t x, int32_t y,
       int32_t width, int32_t height) {
        auto *self = static_cast<WaylandConnProbe *>(data);
        self->rect_x = x;
        self->rect_y = y;
        self->rect_w = width;
        self->rect_h = height;
        self->got_rect = true;
    },
};

std::string icUuidHex(const InputContext *ic) {
    if (!ic) {
        return {};
    }
    const auto &u = ic->uuid();
    std::string out;
    out.reserve(32);
    for (uint8_t b : u) {
        out.push_back(kHexDigits[(b >> 4) & 0x0F]);
        out.push_back(kHexDigits[b & 0x0F]);
    }
    return out;
}

NeximeCandidateWord::NeximeCandidateWord(NeximeEngine *engine, std::string text,
                                         std::string comment, int globalIndex, std::string asyncId)
    : CandidateWord(Text(std::move(text))),
      comment_(std::move(comment)),
      engine_(engine),
      global_index_(globalIndex),
      async_id_(std::move(asyncId)) {
    setNeximeCandidateComment(*this, comment_);
}

void NeximeCandidateWord::select(InputContext *inputContext) const {
    if (engine_ && inputContext) {
        engine_->selectCandidate(inputContext, global_index_, async_id_);
    }
}

NeximeEngine::NeximeEngine(Instance *instance)
    : instance_(instance),
      factory_([](InputContext &ic) { return new NeximeState(ic); }),
      alive_(std::make_shared<bool>(true)) {
    event_dispatcher_.attach(&instance_->eventLoop());
    instance_->inputContextManager().registerProperty("neximeState", &factory_);
    cloudPinyinAction_.registerAction("nexime-cloud-pinyin", &instance_->userInterfaceManager());
    cloudPinyinAction_.setCheckable(true);
    cloudPinyinAction_.setIcon("network-workgroup");
    cloudPinyinAction_.connect<SimpleAction::Activated>([this](InputContext *) {
        if (!seedConfigFromCore()) return;
        config_.cloudPinyin.setValue(!config_.cloudPinyin.value());
        save();
        updateCloudPinyinAction();
        (void)sendCommand({{"type", "fcitx_settings"}});
    });
    reloadConfig();

#ifdef NEXIME_HAVE_WAYLAND_CURSOR_PROBE
    if (auto *wl = wayland()) {
        wl_created_Slot_ =
            wl->call<IWaylandModule::addConnectionCreatedCallback>(
                [this](const std::string &name, wl_display *display,
                       FocusGroup *) {
                    wl_probes_[name] =
                        std::make_unique<WaylandConnProbe>(name, display);
                });
        wl_closed_slot_ =
            wl->call<IWaylandModule::addConnectionClosedCallback>(
                [this](const std::string &name, wl_display *display) {
                    auto it = wl_probes_.find(name);
                    if (it != wl_probes_.end() &&
                        (!display || !it->second ||
                         it->second->display == display)) {
                        wl_probes_.erase(it);
                    }
                });
    }
#endif

    evt_thread_ = std::thread([this]() { eventStreamLoop(); });
}

NeximeEngine::~NeximeEngine() {
    *alive_ = false;
    stop_.store(true);
    {
        std::lock_guard<std::mutex> lk(evt_mu_);
        if (evt_fd_ >= 0) {
            shutdown(evt_fd_, SHUT_RDWR);
        }
    }
    stop_cv_.notify_all();
    if (evt_thread_.joinable()) {
        evt_thread_.join();
    }
    event_dispatcher_.detach();
    {
        std::lock_guard<std::mutex> lk(cmd_mu_);
        if (cmd_fd_ >= 0) {
            close(cmd_fd_);
            cmd_fd_ = -1;
        }
        cmd_rx_buf_.clear();
    }
    wl_created_Slot_.reset();
    wl_closed_slot_.reset();
    wl_probes_.clear();
}

void NeximeEngine::setConfig(const RawConfig &config) {
    config_.load(config, true);
    config_needs_seed_ = false;
    save();
    updateCloudPinyinAction();
    notifySocketConfigChanged();
    (void)sendCommand({{"type", "fcitx_settings"}});
}

void NeximeEngine::reloadConfig() {
    RawConfig raw;
    readAsIni(raw, kConfigPath);
    constexpr const char *settingsKeys[] = {
        "Schema", "TypoTolerant", "OutputScript", "Layout", "PageSize", "UiScale",
        "CloudPinyin", "CloudProvider", "QwenEnabled", "QwenDevice", "AsyncPlugins", "LlmSuggest",
    };
    config_needs_seed_ = std::none_of(std::begin(settingsKeys), std::end(settingsKeys),
                                     [&raw](const char *key) { return raw.valueByPath(key); });
    config_.load(raw);
    updateCloudPinyinAction();
    notifySocketConfigChanged();
    (void)sendCommand({{"type", "fcitx_settings"}});
}

bool NeximeEngine::seedConfigFromCore() {
    if (!config_needs_seed_) return true;
    const auto reply = exchangeCommand({{"type", "get_fcitx_settings"}});
    if (!reply || reply->value("type", "") != "fcitx_settings_snapshot") return false;

    RawConfig raw;
    try {
        const auto &settings = reply->at("fcitxSettings");
        const auto &cloud = settings.at("cloudPinyin");
        const auto boolean = [&raw](const char *option, const nlohmann::json &value) {
            raw.setValueByPath(option, value.get<bool>() ? "True" : "False");
        };
        raw.setValueByPath("Schema", settings.at("schemaId").get<std::string>());
        boolean("TypoTolerant", settings.at("typoTolerant"));
        raw.setValueByPath("OutputScript", settings.at("outputScript").get<std::string>());
        raw.setValueByPath("Layout", settings.at("layout").get<std::string>());
        raw.setValueByPath("PageSize", std::to_string(settings.at("pageSize").get<int>()));
        const auto scale = settings.at("uiScale").get<double>();
        if (!(scale >= 0.75 && scale <= 1.5)) return false;
        raw.setValueByPath("UiScale", std::to_string(std::lround(scale * 100)));
        boolean("CloudPinyin", cloud.at("enabled"));
        const auto provider = cloud.at("provider").get<std::string>();
        raw.setValueByPath("CloudProvider", provider == "auto" ? "auto_" : provider);
        boolean("QwenEnabled", settings.at("qwenEnabled"));
        raw.setValueByPath("QwenDevice", settings.at("qwenDevice").get<std::string>());
        boolean("AsyncPlugins", settings.at("asyncPlugins"));
        boolean("LlmSuggest", settings.at("llmSuggest"));
    } catch (const nlohmann::json::exception &) {
        return false;
    }
    config_.load(raw, true);
    if (!safeSaveAsIni(config_, kConfigPath)) return false;
    config_needs_seed_ = false;
    updateCloudPinyinAction();
    return true;
}

void NeximeEngine::updateCloudPinyinAction() {
    const bool enabled = config_.cloudPinyin.value();
    cloudPinyinAction_.setChecked(enabled);
    cloudPinyinAction_.setShortText(enabled ? "云拼音：开" : "云拼音：关");
    for (auto &[id, ref] : active_ics_) {
        if (auto *ic = ref.get()) cloudPinyinAction_.update(ic);
    }
}

nlohmann::json NeximeEngine::coreSettings() const {
    const auto provider = config_.cloudProvider.value();
    return {
        {"schemaId", NeximeSchemaToString(config_.schema.value())},
        {"typoTolerant", config_.typoTolerant.value()},
        {"outputScript", NeximeScriptToString(config_.outputScript.value())},
        {"layout", NeximeLayoutToString(config_.layout.value())},
        {"pageSize", config_.pageSize.value()},
        {"uiScale", config_.uiScale.value() / 100.0},
        {"cloudPinyin", {
            {"enabled", config_.cloudPinyin.value()},
            {"provider", provider == NeximeCloudProvider::auto_ ? "auto" : NeximeCloudProviderToString(provider)},
        }},
        {"qwenEnabled", config_.qwenEnabled.value()},
        {"qwenDevice", NeximeDeviceToString(config_.qwenDevice.value())},
        {"asyncPlugins", config_.asyncPlugins.value()},
        {"llmSuggest", config_.llmSuggest.value()},
    };
}

void NeximeEngine::save() {
    if (!config_needs_seed_) safeSaveAsIni(config_, kConfigPath);
}

std::string NeximeEngine::extractContext(InputContext *ic,
                                         NeximeState *state) const {
    if (ic && (ic->capabilityFlags().test(CapabilityFlag::Password) ||
               ic->capabilityFlags().test(CapabilityFlag::Sensitive))) {
        return {};
    }
    const std::vector<std::string> rollingChars =
        state ? splitUtf8(utf8Tail(state->rolling_ctx_, kMaxContextChars))
              : std::vector<std::string>{};

    if (ic && ic->capabilityFlags().test(CapabilityFlag::SurroundingText) &&
        ic->surroundingText().isValid()) {
        const auto &st = ic->surroundingText();
        auto chars = splitUtf8(st.text());
        const size_t cursor = std::min<size_t>(st.cursor(), chars.size());
        if (cursor > 0) {
            const size_t start =
                (cursor > kMaxContextChars) ? (cursor - kMaxContextChars) : 0;
            std::vector<std::string> beforeChars(
                chars.begin() + static_cast<std::ptrdiff_t>(start),
                chars.begin() + static_cast<std::ptrdiff_t>(cursor));
            return mergeSurroundingAndRolling(beforeChars, rollingChars,
                                              kMaxContextChars);
        }
    }
    return joinUtf8Tail(rollingChars, kMaxContextChars);
}

void NeximeEngine::appendRollingCtx(NeximeState *state,
                                    const std::string &committed) {
    if (!state || committed.empty() ||
        state->ic_.capabilityFlags().test(CapabilityFlag::Password) ||
        state->ic_.capabilityFlags().test(CapabilityFlag::Sensitive)) {
        return;
    }
    state->rolling_ctx_ = utf8Tail(state->rolling_ctx_ + committed, kMaxContextChars);
}

void NeximeEngine::trackPassthroughKey(NeximeState *state,
                                       const KeyEvent &event) {
    if (!state || event.isRelease() ||
        state->ic_.capabilityFlags().test(CapabilityFlag::Password) ||
        state->ic_.capabilityFlags().test(CapabilityFlag::Sensitive)) {
        return;
    }
    const bool hasNonShiftMod = event.key().states().testAny(KeyStates{
        KeyState::Ctrl_Alt, KeyState::Super, KeyState::Super2,
        KeyState::Hyper, KeyState::Meta});
    if (hasNonShiftMod) {
        return;
    }
    const uint32_t sym = static_cast<uint32_t>(event.key().sym());
    if (sym == FcitxKey_BackSpace) {
        utf8PopBack(state->rolling_ctx_);
    } else if (sym == FcitxKey_space) {
        appendRollingCtx(state, " ");
    } else if (sym >= 33 && sym <= 126) {
        appendRollingCtx(state, std::string(1, static_cast<char>(sym)));
    }
}

std::optional<ProbedWaylandCursor>
NeximeEngine::probeWaylandV2Cursor(InputContext *ic, NeximeState *state,
                                   const KeyEvent &event) {
#ifdef NEXIME_HAVE_WAYLAND_CURSOR_PROBE
    if (!ic || !state || std::string_view(ic->frontend()) != "wayland_v2") {
        return std::nullopt;
    }

    if ((event.isRelease() || event.key().isModifier()) &&
        state->last_wayland_cursor_.has_value()) {
        return state->last_wayland_cursor_;
    }

    auto *wlim = waylandim();
    if (!wlim) {
        return state->last_wayland_cursor_;
    }

    auto *imV2 = wlim->call<IWaylandIMModule::getInputMethodV2>(ic);
    wl_proxy *imProxy = extractValidatedImV2Proxy(imV2);
    if (!imProxy) {
        return state->last_wayland_cursor_;
    }

    wl_display *targetDisplay = wl_proxy_get_display(imProxy);
    if (!targetDisplay) {
        return state->last_wayland_cursor_;
    }

    std::string connName;
    const std::string disp = ic->display();
    constexpr std::string_view kPrefix = "wayland:";
    if (disp.rfind(kPrefix, 0) == 0) {
        connName = disp.substr(kPrefix.size());
    }

    WaylandConnProbe *probe = nullptr;
    auto it = wl_probes_.find(connName);
    if (it != wl_probes_.end() && it->second &&
        it->second->display == targetDisplay) {
        probe = it->second.get();
    } else {
        for (const auto &[_, candidate] : wl_probes_) {
            if (candidate && candidate->display == targetDisplay) {
                probe = candidate.get();
                break;
            }
        }
    }
    if (!probe) {
        return state->last_wayland_cursor_;
    }

    const bool forceBinarySearch = !state->composing_;
    if (auto res = probe->probe(imProxy, state, forceBinarySearch)) {
        return res;
    }
    return state->last_wayland_cursor_;
#else
    return std::nullopt;
#endif
}

std::string NeximeEngine::subModeLabelImpl(const InputMethodEntry &,
                                           InputContext &ic) {
    auto *state = ic.propertyFor(&factory_);
    if (state && !state->sub_mode_.empty()) {
        return state->sub_mode_;
    }
    return "中";
}

} // namespace fcitx

#ifdef FCITX_ADDON_FACTORY_V2_BACKWARDS
FCITX_ADDON_FACTORY_V2_BACKWARDS(nexime, fcitx::NeximeFactory)
#else
FCITX_ADDON_FACTORY(fcitx::NeximeFactory)
extern "C" FCITX_ADDON_EXPORT fcitx::AddonFactory *fcitx_addon_factory_instance_nexime() {
    return fcitx_addon_factory_instance();
}
#endif
