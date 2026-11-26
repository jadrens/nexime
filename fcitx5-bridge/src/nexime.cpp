#include "nexime.h"

#include <algorithm>
#include <array>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <poll.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>
#include <utility>
#include <vector>

#include <fcitx-utils/capabilityflags.h>
#include <fcitx-utils/eventdispatcher.h>
#include <fcitx-utils/keysym.h>
#include <fcitx-utils/textformatflags.h>
#include <fcitx/inputcontextmanager.h>
#include <fcitx/inputpanel.h>

#include "input-method-unstable-v2-client-protocol.h"
#include "viewporter-client-protocol.h"
#include "xdg-output-unstable-v1-client-protocol.h"

namespace fcitx {

namespace {

constexpr size_t kMaxContextChars = 96;
constexpr int kProbeSurfaceWidth = 4096;
constexpr const char kHexDigits[] = "0123456789abcdef";

int hexVal(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
    if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
    return -1;
}

std::optional<ICUUID> hexToIcUuid(const std::string &hex) {
    if (hex.size() != 32) {
        return std::nullopt;
    }
    ICUUID uuid{};
    for (size_t i = 0; i < 16; ++i) {
        int hi = hexVal(hex[2 * i]);
        int lo = hexVal(hex[2 * i + 1]);
        if (hi < 0 || lo < 0) {
            return std::nullopt;
        }
        uuid[i] = static_cast<uint8_t>((hi << 4) | lo);
    }
    return uuid;
}

std::vector<std::string> splitUtf8(const std::string &s) {
    std::vector<std::string> out;
    size_t i = 0;
    while (i < s.size()) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        size_t len = 1;
        if ((c & 0x80) == 0) {
            len = 1;
        } else if ((c & 0xE0) == 0xC0) {
            len = 2;
        } else if ((c & 0xF0) == 0xE0) {
            len = 3;
        } else if ((c & 0xF8) == 0xF0) {
            len = 4;
        }
        if (i + len > s.size()) {
            len = s.size() - i;
        }
        out.push_back(s.substr(i, len));
        i += len;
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
    if (chars.size() <= maxChars) {
        return s;
    }
    return joinUtf8Tail(chars, maxChars);
}

void utf8PopBack(std::string &s) {
    if (s.empty()) {
        return;
    }
    size_t pos = s.size() - 1;
    while (pos > 0 && (static_cast<unsigned char>(s[pos]) & 0xC0) == 0x80) {
        --pos;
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

    // 1. If rolling ends with before (e.g. surrounding only reports current line),
    //    rolling preserves earlier sentences ending at the exact same cursor.
    if (rollingChars.size() >= beforeChars.size() &&
        std::equal(beforeChars.begin(), beforeChars.end(),
                   rollingChars.end() - static_cast<std::ptrdiff_t>(beforeChars.size()))) {
        return joinUtf8Tail(rollingChars, maxChars);
    }

    // 2. If before ends with rolling, surrounding already contains rolling + earlier doc text.
    if (beforeChars.size() >= rollingChars.size() &&
        std::equal(rollingChars.begin(), rollingChars.end(),
                   beforeChars.end() - static_cast<std::ptrdiff_t>(rollingChars.size()))) {
        return joinUtf8Tail(beforeChars, maxChars);
    }

    // 3. Find longest non-trivial suffix of rolling matching a prefix of before.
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

int connectUnixSocket(const std::string &sockPath, int sndTimeoutMs,
                      int rcvTimeoutMs) {
    if (sockPath.empty()) {
        return -1;
    }
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (sockPath.size() >= sizeof(addr.sun_path)) {
        return -1;
    }
    std::strncpy(addr.sun_path, sockPath.c_str(), sizeof(addr.sun_path) - 1);

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        return -1;
    }

    if (sndTimeoutMs > 0) {
        timeval tv{};
        tv.tv_sec = sndTimeoutMs / 1000;
        tv.tv_usec = (sndTimeoutMs % 1000) * 1000;
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    }
    if (rcvTimeoutMs > 0) {
        timeval tv{};
        tv.tv_sec = rcvTimeoutMs / 1000;
        tv.tv_usec = (rcvTimeoutMs % 1000) * 1000;
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    }

    if (connect(fd, reinterpret_cast<sockaddr *>(&addr), sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

bool sendAll(int fd, const std::string &payload, bool &timedOut) {
    timedOut = false;
    size_t sent = 0;
    while (sent < payload.size()) {
        ssize_t n = send(fd, payload.data() + sent, payload.size() - sent,
                         MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                timedOut = true;
            }
            return false;
        }
        if (n == 0) {
            return false;
        }
        sent += static_cast<size_t>(n);
    }
    return true;
}

wl_proxy *extractValidatedImV2Proxy(wayland::ZwpInputMethodV2 *imV2) {
    if (!imV2) {
        return nullptr;
    }
    // Verified via libclassicui.so & libwaylandim.so disassembly:
    // fcitx::wayland::ZwpInputMethodV2 stores its raw zwp_input_method_v2* (wl_proxy*)
    // at byte offset +0x80, with wl_proxy user_data pointing back to `imV2`.
    auto *rawPtr = *reinterpret_cast<wl_proxy *const *>(
        reinterpret_cast<const unsigned char *>(imV2) + 0x80);
    if (!rawPtr) {
        return nullptr;
    }
    if (wl_proxy_get_user_data(rawPtr) != static_cast<void *>(imV2)) {
        return nullptr;
    }
    const char *cls = wl_proxy_get_class(rawPtr);
    if (!cls || std::strcmp(cls, "zwp_input_method_v2") != 0) {
        return nullptr;
    }
    return rawPtr;
}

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

        timespec ts{};
        ts.tv_sec = timeoutMs / 1000;
        ts.tv_nsec = static_cast<long>(timeoutMs % 1000) * 1000000L;
        while (!done) {
            int ret = wl_display_dispatch_queue_timeout(display, queue, &ts);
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
            std::memset(ptr, 0, 4); // 1x1 fully transparent ARGB8888 (0x00000000)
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
        if (popup && surf && viewport && bound_im_proxy == imProxy) {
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

        // Initial 1-roundtrip probe at (4096, 1): maps the 1x1 transparent surface,
        // triggers wl_surface.enter(wl_output) for the active monitor AND yields
        // exact (rect_x, rect_y, rect_w, rect_h).
        if (!probeOnce(kProbeSurfaceWidth, 1, true)) {
            return std::nullopt;
        }

        const WaylandOutputInfo *outInfo = activeOutputInfo();
        const int monLogicalW = outInfo ? outInfo->effectiveLogicalW() : 1920;
        const int monLogicalH =
            std::max<int>(1, outInfo ? outInfo->effectiveLogicalH() : 1080);
        const std::string outputName = outInfo ? outInfo->name : std::string{};

        const bool needBinarySearch =
            forceBinarySearch || !state->has_cached_bottom_y_ ||
            state->cached_monitor_ != outputName;

        int bottomY = state->cached_bottom_y_;
        if (needBinarySearch) {
            int lo = 1;
            if (rect_y > 0) {
                // Already flipped even with popH = 1 -> cursor is at very bottom edge
                lo = 1;
            } else {
                lo = 2;
                int hi = monLogicalH + 1;
                while (lo < hi) {
                    const int mid = lo + (hi - lo) / 2;
                    if (!probeOnce(kProbeSurfaceWidth, mid, false)) {
                        break;
                    }
                    if (rect_y > 0) {
                        hi = mid;
                    } else {
                        lo = mid + 1;
                    }
                }
            }
            bottomY = std::clamp(monLogicalH - lo + 1, 0, monLogicalH);
            state->cached_bottom_y_ = bottomY;
            state->cached_monitor_ = outputName;
            state->has_cached_bottom_y_ = true;
        }

        const int localCursorX =
            std::max(0, static_cast<int>(rect_x) + monLogicalW - kProbeSurfaceWidth);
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
    // global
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
    // global_remove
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
    // geometry
    [](void *, wl_output *, int32_t, int32_t, int32_t, int32_t, int32_t,
       const char *, const char *, int32_t) {},
    // mode
    [](void *data, wl_output *, uint32_t flags, int32_t width, int32_t height,
       int32_t) {
        if (flags & WL_OUTPUT_MODE_CURRENT) {
            auto *info = static_cast<WaylandOutputInfo *>(data);
            info->mode_w = width;
            info->mode_h = height;
        }
    },
    // done
    [](void *, wl_output *) {},
    // scale
    [](void *data, wl_output *, int32_t factor) {
        auto *info = static_cast<WaylandOutputInfo *>(data);
        if (factor > 0) {
            info->scale = factor;
        }
    },
    // name
    [](void *data, wl_output *, const char *name) {
        auto *info = static_cast<WaylandOutputInfo *>(data);
        if (name && *name) {
            info->name = name;
        }
    },
    // description
    [](void *, wl_output *, const char *) {},
};

const zxdg_output_v1_listener WaylandConnProbe::kXdgOutputListener = {
    // logical_position
    [](void *, zxdg_output_v1 *, int32_t, int32_t) {},
    // logical_size
    [](void *data, zxdg_output_v1 *, int32_t width, int32_t height) {
        auto *info = static_cast<WaylandOutputInfo *>(data);
        if (width > 0 && height > 0) {
            info->logical_w = width;
            info->logical_h = height;
        }
    },
    // done
    [](void *, zxdg_output_v1 *) {},
    // name
    [](void *data, zxdg_output_v1 *, const char *name) {
        auto *info = static_cast<WaylandOutputInfo *>(data);
        if (info->name.empty() && name && *name) {
            info->name = name;
        }
    },
    // description
    [](void *, zxdg_output_v1 *, const char *) {},
};

const wl_surface_listener WaylandConnProbe::kSurfaceListener = {
    // enter
    [](void *data, wl_surface *, wl_output *output) {
        auto *self = static_cast<WaylandConnProbe *>(data);
        for (const auto &[_, info] : self->outputs) {
            if (info->output == output) {
                self->entered_output = output;
                break;
            }
        }
    },
    // leave
    [](void *data, wl_surface *, wl_output *output) {
        auto *self = static_cast<WaylandConnProbe *>(data);
        if (self->entered_output == output) {
            self->entered_output = nullptr;
        }
    },
    // preferred_buffer_scale
    [](void *, wl_surface *, int32_t) {},
    // preferred_buffer_transform
    [](void *, wl_surface *, uint32_t) {},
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
                                         std::string comment, int globalIndex)
    : CandidateWord(Text(std::move(text))),
      engine_(engine),
      global_index_(globalIndex) {
    if (!comment.empty()) {
        setComment(Text(std::move(comment)));
    }
}

void NeximeCandidateWord::select(InputContext *inputContext) const {
    if (engine_ && inputContext) {
        engine_->selectCandidate(inputContext, global_index_);
    }
}

NeximeEngine::NeximeEngine(Instance *instance)
    : instance_(instance),
      factory_([](InputContext &ic) { return new NeximeState(ic); }),
      alive_(std::make_shared<bool>(true)) {
    instance_->inputContextManager().registerProperty("neximeState", &factory_);
    reloadConfig();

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
                [this](const std::string &name, wl_display *) {
                    wl_probes_.erase(name);
                });
    }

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
    safeSaveAsIni(config_, StandardPathsType::PkgConfig, "conf/nexime.conf");
    notifySocketConfigChanged();
}

void NeximeEngine::reloadConfig() {
    readAsIni(config_, StandardPathsType::PkgConfig, "conf/nexime.conf");
    notifySocketConfigChanged();
}

void NeximeEngine::save() {
    safeSaveAsIni(config_, StandardPathsType::PkgConfig, "conf/nexime.conf");
}

void NeximeEngine::notifySocketConfigChanged() {
    const std::string target = resolvedSocketPath();
    {
        std::lock_guard<std::mutex> lk(cmd_mu_);
        if (cmd_fd_ >= 0 && cmd_sock_path_ != target) {
            close(cmd_fd_);
            cmd_fd_ = -1;
            cmd_rx_buf_.clear();
        }
    }
    {
        std::lock_guard<std::mutex> lk(evt_mu_);
        if (evt_fd_ >= 0 && evt_sock_path_ != target) {
            shutdown(evt_fd_, SHUT_RDWR);
        }
    }
}

std::string NeximeEngine::resolvedSocketPath() const {
    if (!config_.socketPath.value().empty()) {
        return config_.socketPath.value();
    }
    const char *xdg = std::getenv("XDG_RUNTIME_DIR");
    if (xdg && std::strlen(xdg) > 0) {
        return std::string(xdg) + "/nexime.sock";
    }
    return "/tmp/nexime-" + std::to_string(getuid()) + ".sock";
}

std::string NeximeEngine::extractContext(InputContext *ic,
                                         NeximeState *state) const {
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
    if (!state || committed.empty()) {
        return;
    }
    state->rolling_ctx_ = utf8Tail(state->rolling_ctx_ + committed, kMaxContextChars);
}

void NeximeEngine::trackPassthroughKey(NeximeState *state,
                                       const KeyEvent &event) {
    if (!state || event.isRelease()) {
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
    if (!ic || !state || ic->frontendName() != "wayland_v2") {
        return std::nullopt;
    }

    // Key releases and pure modifier presses never open a new candidate panel;
    // reuse last probed cursor if available to avoid unnecessary Wayland roundtrips.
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

    std::string connName;
    const std::string disp = ic->display();
    constexpr std::string_view kPrefix = "wayland:";
    if (disp.rfind(kPrefix, 0) == 0) {
        connName = disp.substr(kPrefix.size());
    }

    WaylandConnProbe *probe = nullptr;
    auto it = wl_probes_.find(connName);
    if (it != wl_probes_.end()) {
        probe = it->second.get();
    } else if (!wl_probes_.empty()) {
        probe = wl_probes_.begin()->second.get();
    }
    if (!probe) {
        return state->last_wayland_cursor_;
    }

    const bool forceBinarySearch = !state->composing_;
    if (auto res = probe->probe(imProxy, state, forceBinarySearch)) {
        return res;
    }
    return state->last_wayland_cursor_;
}

void NeximeEngine::trackIC(InputContext *ic, NeximeState *state) {
    if (!ic || !state || state->uuid_hex_.empty()) {
        return;
    }
    if (active_ics_.size() > 64) {
        for (auto it = active_ics_.begin(); it != active_ics_.end();) {
            if (!it->second.isValid()) {
                it = active_ics_.erase(it);
            } else {
                ++it;
            }
        }
    }
    active_ics_[state->uuid_hex_] = ic->watch();
}

InputContext *NeximeEngine::lookupIC(const std::string &uuidHex) {
    if (uuidHex.empty()) {
        return nullptr;
    }
    auto it = active_ics_.find(uuidHex);
    if (it != active_ics_.end()) {
        if (auto *ic = it->second.get()) {
            return ic;
        }
        active_ics_.erase(it);
    }
    if (auto parsed = hexToIcUuid(uuidHex)) {
        if (auto *ic = instance_->inputContextManager().findByUUID(*parsed)) {
            active_ics_[uuidHex] = ic->watch();
            return ic;
        }
    }
    return nullptr;
}

std::string NeximeEngine::subModeLabelImpl(const InputMethodEntry &,
                                           InputContext &ic) {
    auto *state = ic.propertyFor(&factory_);
    if (state && !state->sub_mode_.empty()) {
        return state->sub_mode_;
    }
    return "中";
}

void NeximeEngine::clearPanelUI(InputContext *ic) {
    if (!ic) {
        return;
    }
    auto &panel = ic->inputPanel();
    panel.reset();
    panel.setCustomInputPanelCallback(nullptr);
    ic->updatePreedit();
    ic->updateUserInterface(UserInterfaceComponent::InputPanel);
}

void NeximeEngine::applyRenderSummary(InputContext *ic, NeximeState *state,
                                      const nlohmann::json &msg) {
    if (!ic || !state) {
        return;
    }

    if (msg.contains("subMode") && msg["subMode"].is_string()) {
        std::string newSubMode = msg["subMode"].get<std::string>();
        if (!newSubMode.empty() && newSubMode != state->sub_mode_) {
            state->sub_mode_ = std::move(newSubMode);
            ic->updateUserInterface(UserInterfaceComponent::StatusArea);
        }
    }

    const std::string preedit = msg.value("preedit", std::string{});
    const std::string auxUp = msg.value("auxUp", std::string{});
    const bool useOverlay = msg.value("useOverlay", false);
    const int pageSize = std::max(1, msg.value("pageSize", 5));
    const int cursorInPage = std::max(0, msg.value("cursorInPage", 0));

    struct CandItem {
        std::string text;
        std::string comment;
        int globalIndex;
    };
    std::vector<CandItem> candidates;
    if (msg.contains("candidates") && msg["candidates"].is_array()) {
        const auto &arr = msg["candidates"];
        candidates.reserve(arr.size());
        for (size_t i = 0; i < arr.size(); ++i) {
            const auto &item = arr[i];
            if (item.is_object()) {
                CandItem c;
                c.text = item.value("text", std::string{});
                c.comment = item.value("comment", std::string{});
                c.globalIndex =
                    item.value("globalIndex", static_cast<int>(i));
                candidates.push_back(std::move(c));
            } else if (item.is_string()) {
                candidates.push_back(
                    CandItem{item.get<std::string>(), "", static_cast<int>(i)});
            }
        }
    }

    auto &panel = ic->inputPanel();
    if (preedit.empty() && candidates.empty()) {
        state->composing_ = false;
        state->has_cached_bottom_y_ = false;
        panel.reset();
        panel.setCustomInputPanelCallback(nullptr);
        ic->updatePreedit();
        ic->updateUserInterface(UserInterfaceComponent::InputPanel);
        return;
    }

    state->composing_ = true;
    panel.reset();

    const bool effectiveOverlay =
        useOverlay && !config_.forceClassicUI.value();

    Text preeditText(preedit, TextFormatFlag::Underline);
    preeditText.setCursor(static_cast<int>(preedit.size()));

    if (ic->capabilityFlags().test(CapabilityFlag::Preedit)) {
        panel.setClientPreedit(preeditText);
    } else if (!effectiveOverlay) {
        panel.setPreedit(preeditText);
    }

    if (effectiveOverlay) {
        // Hide ClassicUI popup completely while inline clientPreedit stays active,
        // allowing nexime-overlay (Wayland layer-shell WebView) to draw Rich HTML UI.
        panel.setCustomInputPanelCallback([](InputContext *) {});
    } else {
        panel.setCustomInputPanelCallback(nullptr);
        if (!auxUp.empty()) {
            panel.setAuxUp(Text(auxUp));
        }
        if (!candidates.empty()) {
            auto candList = std::make_unique<CommonCandidateList>();
            candList->setPageSize(pageSize);
            candList->setLayoutHint(CandidateLayoutHint::Horizontal);

            static constexpr std::array<KeySym, 9> kSelectionSyms = {
                FcitxKey_1, FcitxKey_2, FcitxKey_3, FcitxKey_4, FcitxKey_5,
                FcitxKey_6, FcitxKey_7, FcitxKey_8, FcitxKey_9,
            };
            const int selCount = std::min<int>(pageSize, 9);
            KeyList selKeys;
            selKeys.reserve(static_cast<size_t>(selCount));
            for (int i = 0; i < selCount; ++i) {
                selKeys.emplace_back(kSelectionSyms[static_cast<size_t>(i)]);
            }
            candList->setSelectionKey(selKeys);

            for (const auto &c : candidates) {
                candList->append<NeximeCandidateWord>(this, c.text, c.comment,
                                                      c.globalIndex);
            }
            if (candList->size() > 0) {
                const int clampedCursor =
                    std::min(cursorInPage, candList->size() - 1);
                candList->setCursorIndex(clampedCursor);
            }
            panel.setCandidateList(std::move(candList));
        }
    }

    ic->updatePreedit();
    ic->updateUserInterface(UserInterfaceComponent::InputPanel);
}

void NeximeEngine::applyKeyReply(InputContext *ic, NeximeState *state,
                                 const nlohmann::json &reply) {
    if (!ic || !state) {
        return;
    }

    if (reply.contains("seq") && reply["seq"].is_number()) {
        const uint64_t rseq = reply["seq"].get<uint64_t>();
        state->last_seq_ = std::max(state->last_seq_, rseq);
        state->req_seq_ = std::max(state->req_seq_, rseq);
    }

    if (reply.contains("subMode") && reply["subMode"].is_string()) {
        std::string newSubMode = reply["subMode"].get<std::string>();
        if (!newSubMode.empty() && newSubMode != state->sub_mode_) {
            state->sub_mode_ = std::move(newSubMode);
            ic->updateUserInterface(UserInterfaceComponent::StatusArea);
        }
    }

    const std::string commit = reply.value("commit", std::string{});
    if (!commit.empty()) {
        state->composing_ = false;
        state->has_cached_bottom_y_ = false;
        clearPanelUI(ic);
        ic->commitString(commit);
        appendRollingCtx(state, commit);
    }

    applyRenderSummary(ic, state, reply);
}

std::optional<nlohmann::json>
NeximeEngine::sendCommand(const nlohmann::json &req) {
    std::lock_guard<std::mutex> lk(cmd_mu_);
    const std::string sockPath = resolvedSocketPath();
    const std::string payload = req.dump() + "\n";

    if (cmd_fd_ >= 0 && cmd_sock_path_ != sockPath) {
        close(cmd_fd_);
        cmd_fd_ = -1;
        cmd_rx_buf_.clear();
    }

    for (int attempt = 0; attempt < 2; ++attempt) {
        if (cmd_fd_ < 0) {
            // SO_SNDTIMEO = 30ms, SO_RCVTIMEO = 60ms
            cmd_fd_ = connectUnixSocket(sockPath, 30, 60);
            if (cmd_fd_ < 0) {
                return std::nullopt;
            }
            cmd_sock_path_ = sockPath;
            cmd_rx_buf_.clear();
        }

        bool timedOut = false;
        if (!sendAll(cmd_fd_, payload, timedOut)) {
            close(cmd_fd_);
            cmd_fd_ = -1;
            cmd_rx_buf_.clear();
            if (timedOut) {
                return std::nullopt;
            }
            continue;
        }

        char buf[4096];
        bool readOk = true;
        std::string line;
        while (true) {
            auto nl = cmd_rx_buf_.find('\n');
            if (nl != std::string::npos) {
                line = cmd_rx_buf_.substr(0, nl);
                cmd_rx_buf_.erase(0, nl + 1);
                if (!line.empty() && line.back() == '\r') {
                    line.pop_back();
                }
                break;
            }
            ssize_t n = recv(cmd_fd_, buf, sizeof(buf), 0);
            if (n < 0) {
                if (errno == EINTR) {
                    continue;
                }
                if (errno == EAGAIN || errno == EWOULDBLOCK) {
                    timedOut = true;
                }
                readOk = false;
                break;
            }
            if (n == 0) {
                readOk = false;
                break;
            }
            cmd_rx_buf_.append(buf, static_cast<size_t>(n));
        }

        if (!readOk) {
            close(cmd_fd_);
            cmd_fd_ = -1;
            cmd_rx_buf_.clear();
            if (timedOut) {
                return std::nullopt;
            }
            continue;
        }

        auto parsed = nlohmann::json::parse(line, nullptr, false);
        if (parsed.is_discarded() || !parsed.is_object()) {
            close(cmd_fd_);
            cmd_fd_ = -1;
            cmd_rx_buf_.clear();
            return std::nullopt;
        }
        return parsed;
    }

    return std::nullopt;
}

void NeximeEngine::activate(const InputMethodEntry &,
                            InputContextEvent &event) {
    auto *ic = event.inputContext();
    if (!ic) {
        return;
    }
    auto *state = ic->propertyFor(&factory_);
    trackIC(ic, state);
    ic->updateUserInterface(UserInterfaceComponent::StatusArea);
}

void NeximeEngine::deactivate(const InputMethodEntry &,
                              InputContextEvent &event) {
    auto *ic = event.inputContext();
    if (!ic) {
        return;
    }
    auto *state = ic->propertyFor(&factory_);
    const std::string uuidHex = state ? state->uuid_hex_ : icUuidHex(ic);
    if (state) {
        state->composing_ = false;
        state->has_cached_bottom_y_ = false;
        state->last_seq_ = std::max(state->last_seq_, state->req_seq_) + 1;
        state->req_seq_ = state->last_seq_;
    }

    const char *reason =
        (event.type() == EventType::InputContextSwitchInputMethod)
            ? "switch_im"
            : "focus_out";

    auto replyOpt = sendCommand(nlohmann::json{
        {"type", "reset"},
        {"ic", uuidHex},
        {"reason", reason},
    });

    clearPanelUI(ic);

    if (replyOpt.has_value()) {
        const std::string commit = replyOpt->value("commit", std::string{});
        if (!commit.empty()) {
            ic->commitString(commit);
            appendRollingCtx(state, commit);
        }
    }
}

void NeximeEngine::reset(const InputMethodEntry &, InputContextEvent &event) {
    auto *ic = event.inputContext();
    if (!ic) {
        return;
    }
    auto *state = ic->propertyFor(&factory_);
    const std::string uuidHex = state ? state->uuid_hex_ : icUuidHex(ic);
    if (state) {
        state->composing_ = false;
        state->has_cached_bottom_y_ = false;
        state->last_seq_ = std::max(state->last_seq_, state->req_seq_) + 1;
        state->req_seq_ = state->last_seq_;
    }

    (void)sendCommand(nlohmann::json{
        {"type", "reset"},
        {"ic", uuidHex},
        {"reason", "reset"},
    });

    clearPanelUI(ic);
}

void NeximeEngine::selectCandidate(InputContext *ic, int globalIdx) {
    if (!ic) {
        return;
    }
    auto *state = ic->propertyFor(&factory_);
    if (!state) {
        return;
    }
    trackIC(ic, state);

    auto replyOpt = sendCommand(nlohmann::json{
        {"type", "select_candidate"},
        {"ic", state->uuid_hex_},
        {"globalIndex", globalIdx},
    });
    if (replyOpt.has_value()) {
        applyKeyReply(ic, state, *replyOpt);
    }
}

void NeximeEngine::keyEvent(const InputMethodEntry &, KeyEvent &event) {
    auto *ic = event.inputContext();
    if (!ic) {
        return;
    }
    auto *state = ic->propertyFor(&factory_);
    if (!state) {
        return;
    }
    trackIC(ic, state);

    const std::string frontend(ic->frontendName());
    const bool relativeRect =
        ic->capabilityFlags().test(CapabilityFlag::RelativeRect);

    nlohmann::json cursorJson;
    if (frontend == "wayland_v2") {
        if (auto probed = probeWaylandV2Cursor(ic, state, event)) {
            cursorJson = nlohmann::json{
                {"x", probed->x},
                {"y", probed->y},
                {"w", probed->w},
                {"h", probed->h},
                {"scale", 1.0},
                {"display", ic->display()},
                {"frontend", "wayland_v2"},
                {"relativeRect", false},
                {"monitorRelative", true},
                {"monitor", probed->monitor},
            };
        }
    }

    if (cursorJson.is_null()) {
        const auto &rect = ic->cursorRect();
        const double scale = ic->scaleFactor() > 0.0 ? ic->scaleFactor() : 1.0;
        cursorJson = nlohmann::json{
            {"x", rect.left()},
            {"y", rect.top()},
            {"w", rect.width()},
            {"h", rect.height()},
            {"scale", scale},
            {"display", ic->display()},
            {"frontend", frontend},
            {"relativeRect", relativeRect},
        };
    }

    state->req_seq_ = std::max(state->req_seq_, state->last_seq_) + 1;
    const uint64_t seq = state->req_seq_;

    nlohmann::json req{
        {"type", "key_event"},
        {"ic", state->uuid_hex_},
        {"program", ic->program()},
        {"seq", seq},
        {"sym", static_cast<uint32_t>(event.key().sym())},
        {"key", event.key().toString()},
        {"states", static_cast<uint32_t>(event.key().states())},
        {"isRelease", event.isRelease()},
        {"ctx", extractContext(ic, state)},
        {"forceClassicUI", config_.forceClassicUI.value()},
        {"cursor", std::move(cursorJson)},
    };

    auto replyOpt = sendCommand(req);
    if (!replyOpt.has_value()) {
        // Daemon unreachable: clear any stale composing state so normal ASCII keys pass through cleanly
        if (state->composing_) {
            state->composing_ = false;
            clearPanelUI(ic);
        }
        state->has_cached_bottom_y_ = false;
        trackPassthroughKey(state, event);
        return;
    }

    applyKeyReply(ic, state, *replyOpt);
    if (!state->composing_) {
        state->has_cached_bottom_y_ = false;
    }

    if (replyOpt->value("handled", false)) {
        event.filterAndAccept();
    } else {
        trackPassthroughKey(state, event);
    }
}

void NeximeEngine::eventStreamLoop() {
    auto waitReconnect = [this]() {
        std::unique_lock<std::mutex> lk(evt_mu_);
        stop_cv_.wait_for(lk, std::chrono::milliseconds(500),
                          [this]() { return stop_.load(); });
    };

    while (!stop_.load()) {
        const std::string sockPath = resolvedSocketPath();
        int fd = connectUnixSocket(sockPath, 200, 0);
        if (fd < 0) {
            waitReconnect();
            continue;
        }

        bool timedOut = false;
        const std::string subMsg = "{\"type\":\"subscribe_events\"}\n";
        if (!sendAll(fd, subMsg, timedOut)) {
            close(fd);
            waitReconnect();
            continue;
        }

        {
            std::lock_guard<std::mutex> lk(evt_mu_);
            if (stop_.load()) {
                close(fd);
                break;
            }
            evt_fd_ = fd;
            evt_sock_path_ = sockPath;
        }

        std::string rxBuf;
        char buf[4096];

        while (!stop_.load()) {
            pollfd pfd{};
            pfd.fd = fd;
            pfd.events = POLLIN;

            int rc = poll(&pfd, 1, 250);
            if (stop_.load()) {
                break;
            }
            if (rc == 0) {
                continue;
            }
            if (rc < 0) {
                if (errno == EINTR) {
                    continue;
                }
                break;
            }

            if (pfd.revents & (POLLIN | POLLHUP | POLLERR)) {
                ssize_t n = recv(fd, buf, sizeof(buf), MSG_DONTWAIT);
                if (n > 0) {
                    rxBuf.append(buf, static_cast<size_t>(n));
                    while (true) {
                        auto nl = rxBuf.find('\n');
                        if (nl == std::string::npos) {
                            break;
                        }
                        std::string line = rxBuf.substr(0, nl);
                        rxBuf.erase(0, nl + 1);
                        if (!line.empty() && line.back() == '\r') {
                            line.pop_back();
                        }
                        if (!line.empty()) {
                            handleAsyncEventLine(line);
                        }
                    }
                    if (rxBuf.size() > (1u << 20)) {
                        // Guard against unbounded malformed frame
                        break;
                    }
                } else if (n == 0) {
                    break;
                } else {
                    if (errno == EINTR || errno == EAGAIN ||
                        errno == EWOULDBLOCK) {
                        continue;
                    }
                    break;
                }
            }
        }

        {
            std::lock_guard<std::mutex> lk(evt_mu_);
            evt_fd_ = -1;
        }
        close(fd);

        if (!stop_.load()) {
            waitReconnect();
        }
    }
}

void NeximeEngine::handleAsyncEventLine(const std::string &line) {
    auto msg = nlohmann::json::parse(line, nullptr, false);
    if (msg.is_discarded() || !msg.is_object()) {
        return;
    }

    const std::string type = msg.value("type", std::string{});
    if (type == "subscribed") {
        return;
    }

    if (type == "state_update") {
        instance_->eventDispatcher().schedule(
            [this, alive = alive_, msg = std::move(msg)]() {
                if (!*alive) {
                    return;
                }
                const std::string icHex = msg.value("ic", std::string{});
                if (icHex.empty()) {
                    return;
                }
                InputContext *ic = lookupIC(icHex);
                if (!ic) {
                    return;
                }
                auto *state = ic->propertyFor(&factory_);
                if (!state) {
                    return;
                }
                if (msg.contains("seq") && msg["seq"].is_number()) {
                    const uint64_t seq = msg["seq"].get<uint64_t>();
                    if (seq < state->last_seq_) {
                        return;
                    }
                    state->last_seq_ = seq;
                    state->req_seq_ = std::max(state->req_seq_, seq);
                }
                applyRenderSummary(ic, state, msg);
            });
    } else if (type == "commit") {
        instance_->eventDispatcher().schedule(
            [this, alive = alive_, msg = std::move(msg)]() {
                if (!*alive) {
                    return;
                }
                const std::string icHex = msg.value("ic", std::string{});
                if (icHex.empty()) {
                    return;
                }
                InputContext *ic = lookupIC(icHex);
                if (!ic || !ic->hasFocus()) {
                    return;
                }
                const std::string text = msg.value("text", std::string{});
                auto *state = ic->propertyFor(&factory_);
                if (state) {
                    state->composing_ = false;
                    state->has_cached_bottom_y_ = false;
                    if (msg.contains("seq") && msg["seq"].is_number()) {
                        const uint64_t seq = msg["seq"].get<uint64_t>();
                        state->last_seq_ = std::max(state->last_seq_, seq);
                        state->req_seq_ = std::max(state->req_seq_, seq);
                    } else {
                        // WebView click increments session.seq by 1 in core and immediately
                        // follows `commit` with a `state_update` carrying that new `seq`
                        // (needed for partial candidate selection!). Keep `last_seq_`
                        // monotonic without overshooting that `state_update`, while advancing
                        // `req_seq_` so the next key_event stays strictly above it.
                        state->req_seq_ =
                            std::max(state->req_seq_, state->last_seq_ + 1);
                    }
                }
                clearPanelUI(ic);
                if (!text.empty()) {
                    ic->commitString(text);
                    appendRollingCtx(state, text);
                }
            });
    }
}

} // namespace fcitx

FCITX_ADDON_FACTORY_V2_BACKWARDS(nexime, fcitx::NeximeFactory)
