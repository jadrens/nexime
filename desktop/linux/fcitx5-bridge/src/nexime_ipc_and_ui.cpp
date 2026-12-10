#include "nexime.h"
#include <fcitx/statusarea.h>

#include <algorithm>
#include <array>
#include <cerrno>
#include <chrono>
#include <climits>
#include <cstdlib>
#include <cstring>
#include <poll.h>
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

namespace fcitx {

namespace {

constexpr size_t kMaxFrameBytes = 1u << 20;
constexpr int kCmdTotalTimeoutMs = 60;
constexpr int kKeyReplyTimeoutMs = 300;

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

std::string jsonStringOr(const nlohmann::json &obj, const char *key,
                         const std::string &fallback = {}) {
    auto it = obj.find(key);
    if (it != obj.end() && it->is_string()) {
        return it->get<std::string>();
    }
    return fallback;
}

int jsonIntOr(const nlohmann::json &obj, const char *key, int fallback = 0) {
    auto it = obj.find(key);
    if (it == obj.end()) {
        return fallback;
    }
    if (it->is_number_unsigned()) {
        const uint64_t v = it->get<uint64_t>();
        return v > static_cast<uint64_t>(INT_MAX) ? INT_MAX
                                                  : static_cast<int>(v);
    }
    if (it->is_number_integer()) {
        const int64_t v = it->get<int64_t>();
        return static_cast<int>(
            std::clamp<int64_t>(v, INT_MIN, INT_MAX));
    }
    return fallback;
}

bool jsonBoolOr(const nlohmann::json &obj, const char *key,
                bool fallback = false) {
    auto it = obj.find(key);
    if (it != obj.end() && it->is_boolean()) {
        return it->get<bool>();
    }
    return fallback;
}

std::optional<uint64_t> extractSeq(const nlohmann::json &obj) {
    auto it = obj.find("seq");
    if (it == obj.end()) {
        return std::nullopt;
    }
    constexpr uint64_t kMaxSafeSeq = UINT64_MAX - 2;
    if (it->is_number_unsigned()) {
        return std::min<uint64_t>(it->get<uint64_t>(), kMaxSafeSeq);
    }
    if (it->is_number_integer()) {
        const int64_t signedSeq = it->get<int64_t>();
        if (signedSeq >= 0) {
            return std::min<uint64_t>(static_cast<uint64_t>(signedSeq),
                                      kMaxSafeSeq);
        }
    }
    return std::nullopt;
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

} // namespace

void NeximeEngine::notifySocketConfigChanged() {
    const std::string target = resolvedSocketPath();
    {
        std::lock_guard<std::mutex> lk(cmd_mu_);
        cmd_target_sock_path_ = target;
        cmd_settings_sent_ = false;
        if (cmd_fd_ >= 0 && cmd_sock_path_ != target) {
            close(cmd_fd_);
            cmd_fd_ = -1;
            cmd_rx_buf_.clear();
        }
    }
    bool changedEvtTarget = false;
    {
        std::lock_guard<std::mutex> lk(evt_mu_);
        if (evt_target_sock_path_ != target) {
            evt_target_sock_path_ = target;
            ++evt_config_gen_;
            changedEvtTarget = true;
        }
        if (evt_fd_ >= 0 && evt_sock_path_ != target) {
            shutdown(evt_fd_, SHUT_RDWR);
        }
    }
    if (changedEvtTarget) {
        stop_cv_.notify_all();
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

bool NeximeEngine::isIcActiveForNexime(InputContext *ic,
                                       const NeximeState *state) const {
    if (!ic || !state || !ic->hasFocus() || !state->active_) {
        return false;
    }
    const std::string activeIm = instance_->inputMethod(ic);
    if (!activeIm.empty() && activeIm != "nexime") {
        return false;
    }
    return true;
}

void NeximeEngine::clearPanelUI(InputContext *ic) {
    if (!ic) {
        return;
    }
    auto &panel = ic->inputPanel();
    panel.reset();
    setNeximeCustomPanel(panel, nullptr);
    ic->updatePreedit();
    ic->updateUserInterface(UserInterfaceComponent::InputPanel);
}

void NeximeEngine::applyRenderSummary(InputContext *ic, NeximeState *state,
                                      const nlohmann::json &msg) {
    if (!ic || !state) {
        return;
    }

    std::string newSubMode = jsonStringOr(msg, "subMode");
    if (!newSubMode.empty() && newSubMode != state->sub_mode_) {
        state->sub_mode_ = std::move(newSubMode);
        ic->updateUserInterface(UserInterfaceComponent::StatusArea);
    }

    const std::string preedit = jsonStringOr(msg, "preedit");
    const std::string auxUp = jsonStringOr(msg, "auxUp");
    const bool useOverlay = jsonBoolOr(msg, "useOverlay", false);
    const int pageSize = std::max(1, jsonIntOr(msg, "pageSize", 5));
    const int page = std::max(0, jsonIntOr(msg, "page", 0));
    const int cursorInPage = std::max(0, jsonIntOr(msg, "cursorInPage", 0));

    struct CandItem {
        std::string text;
        std::string comment;
        int globalIndex;
        std::string asyncId;
    };
    std::vector<CandItem> candidates;
    auto candsIt = msg.find("candidates");
    if (candsIt != msg.end() && candsIt->is_array()) {
        const auto &arr = *candsIt;
        candidates.reserve(arr.size());
        for (size_t i = 0; i < arr.size(); ++i) {
            const auto &item = arr[i];
            const int defaultGlobalIdx =
                page * pageSize + static_cast<int>(i);
            if (item.is_object()) {
                CandItem c;
                c.text = jsonStringOr(item, "text");
                c.comment = jsonStringOr(item, "comment");
                c.globalIndex = std::max(
                    0, jsonIntOr(item, "globalIndex", defaultGlobalIdx));
                candidates.push_back(std::move(c));
            } else if (item.is_string()) {
                candidates.push_back(
                    CandItem{item.get<std::string>(), "", defaultGlobalIdx, ""});
            }
        }
    }

    std::vector<CandItem> asyncCandidates;
    const int asyncCursor = jsonIntOr(msg, "asyncCursor", -1);
    auto asyncIt = msg.find("asyncCandidates");
    if (asyncIt != msg.end() && asyncIt->is_array()) {
        for (const auto &item : *asyncIt) {
            if (!item.is_object()) continue;
            auto text = jsonStringOr(item, "text");
            auto id = jsonStringOr(item, "id");
            const int index = jsonIntOr(item, "globalIndex", -1);
            if (index < 0 || text.empty() || id.empty()) continue;
            asyncCandidates.push_back(CandItem{std::move(text), jsonStringOr(item, "comment"), index, std::move(id)});
        }
    }

    auto &panel = ic->inputPanel();
    if (preedit.empty() && candidates.empty() && asyncCandidates.empty()) {
        state->composing_ = false;
        state->has_cached_bottom_y_ = false;
        panel.reset();
        setNeximeCustomPanel(panel, nullptr);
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
        setNeximeCustomPanel(panel, [](InputContext *) {});
    } else {
        setNeximeCustomPanel(panel, nullptr);
        if (!auxUp.empty()) {
            panel.setAuxUp(Text(auxUp));
        }
        const bool asyncFocused = asyncCursor >= 0 && static_cast<size_t>(asyncCursor) < asyncCandidates.size();
        if (jsonBoolOr(msg, "reserveAsyncRow", false) || !asyncCandidates.empty()) {
            Text label(asyncCandidates.empty() ? "…" : asyncFocused ? "异步 ↑  " : "异步 ↓  ");
            for (size_t i = 0; i < asyncCandidates.size(); ++i) {
                const bool selected = asyncFocused && static_cast<int>(i) == asyncCursor;
                auto text = asyncCandidates[i].text;
                std::replace(text.begin(), text.end(), '\n', ' ');
                std::replace(text.begin(), text.end(), '\r', ' ');
                label.append((selected ? "›" : "") + std::to_string(i + 1) + "." + text + "  ");
            }
            panel.setAuxDown(label);
        }
        const auto &visibleCandidates = asyncFocused ? asyncCandidates : candidates;
        if (!visibleCandidates.empty()) {
            auto candList = std::make_unique<CommonCandidateList>();
            const int listSize = asyncFocused ? static_cast<int>(asyncCandidates.size()) : pageSize;
            candList->setPageSize(listSize);
            candList->setLayoutHint(CandidateLayoutHint::Horizontal);

            static constexpr std::array<KeySym, 9> kSelectionSyms = {
                FcitxKey_1, FcitxKey_2, FcitxKey_3, FcitxKey_4, FcitxKey_5,
                FcitxKey_6, FcitxKey_7, FcitxKey_8, FcitxKey_9,
            };
            const int selCount = std::min<int>(listSize, 9);
            KeyList selKeys;
            selKeys.reserve(static_cast<size_t>(selCount));
            for (int i = 0; i < selCount; ++i) {
                selKeys.emplace_back(kSelectionSyms[static_cast<size_t>(i)]);
            }
            candList->setSelectionKey(selKeys);

            for (const auto &c : visibleCandidates) {
                candList->append<NeximeCandidateWord>(this, c.text, c.comment,
                                                      c.globalIndex, c.asyncId);
            }
            if (candList->size() > 0) {
                const int clampedCursor =
                    std::min(asyncFocused ? asyncCursor : cursorInPage, candList->size() - 1);
                candList->setGlobalCursorIndex(clampedCursor);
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

    if (auto rseq = extractSeq(reply)) {
        state->last_seq_ = std::max(state->last_seq_, *rseq);
        state->req_seq_ = std::max(state->req_seq_, *rseq);
    }

    std::string newSubMode = jsonStringOr(reply, "subMode");
    if (!newSubMode.empty() && newSubMode != state->sub_mode_) {
        state->sub_mode_ = std::move(newSubMode);
        ic->updateUserInterface(UserInterfaceComponent::StatusArea);
    }

    const std::string commit = jsonStringOr(reply, "commit");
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
NeximeEngine::sendCommand(const nlohmann::json &req, bool *sent) {
    if (!seedConfigFromCore() && req.value("type", "") == "fcitx_settings") {
        return std::nullopt;
    }
    return exchangeCommand(req, sent);
}

std::optional<nlohmann::json>
NeximeEngine::exchangeCommand(const nlohmann::json &req, bool *sent) {
    std::lock_guard<std::mutex> lk(cmd_mu_);
    const int replyTimeout = req.value("type", "") == "key_event"
                                 ? kKeyReplyTimeoutMs : kCmdTotalTimeoutMs;
    const std::string sockPath = cmd_target_sock_path_;
    if (sockPath.empty()) {
        return std::nullopt;
    }

    if (cmd_fd_ >= 0 && cmd_sock_path_ != sockPath) {
        close(cmd_fd_);
        cmd_fd_ = -1;
        cmd_rx_buf_.clear();
    }

    for (int attempt = 0; attempt < 2; ++attempt) {
        if (cmd_fd_ < 0) {
            cmd_fd_ = connectUnixSocket(sockPath, 30, replyTimeout);
            if (cmd_fd_ < 0) {
                return std::nullopt;
            }
            cmd_sock_path_ = sockPath;
            cmd_rx_buf_.clear();
            cmd_settings_sent_ = false;
        }

        auto message = req;
        if (!config_needs_seed_ &&
            (!cmd_settings_sent_ || req.value("type", "") == "fcitx_settings")) {
            message["fcitxSettings"] = coreSettings();
        }
        const std::string payload =
            message.dump(-1, ' ', false, nlohmann::json::error_handler_t::replace) + "\n";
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
        if (sent) *sent = true;

        const auto deadline =
            std::chrono::steady_clock::now() +
            std::chrono::milliseconds(replyTimeout);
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
            if (cmd_rx_buf_.size() > kMaxFrameBytes) {
                readOk = false;
                break;
            }
            const auto nowTp = std::chrono::steady_clock::now();
            if (nowTp >= deadline) {
                readOk = false;
                break;
            }
            const int remMs = std::max(
                1,
                static_cast<int>(
                    std::chrono::duration_cast<std::chrono::milliseconds>(
                        deadline - nowTp)
                        .count()));

            pollfd pfd{};
            pfd.fd = cmd_fd_;
            pfd.events = POLLIN;
            int prc = poll(&pfd, 1, remMs);
            if (prc == 0) {
                readOk = false;
                break;
            }
            if (prc < 0) {
                if (errno == EINTR) {
                    continue;
                }
                readOk = false;
                break;
            }

            ssize_t n = recv(cmd_fd_, buf, sizeof(buf), MSG_DONTWAIT);
            if (n < 0) {
                if (errno == EINTR || errno == EAGAIN ||
                    errno == EWOULDBLOCK) {
                    continue;
                }
                readOk = false;
                break;
            }
            if (n == 0) {
                readOk = false;
                break;
            }
            cmd_rx_buf_.append(buf, static_cast<size_t>(n));
            if (cmd_rx_buf_.size() > kMaxFrameBytes) {
                readOk = false;
                break;
            }
        }

        if (!readOk) {
            close(cmd_fd_);
            cmd_fd_ = -1;
            cmd_rx_buf_.clear();
            // The core may already have applied the command. Never replay it.
            return std::nullopt;
        }

        auto parsed = nlohmann::json::parse(line, nullptr, false);
        if (parsed.is_discarded() || !parsed.is_object()) {
            close(cmd_fd_);
            cmd_fd_ = -1;
            cmd_rx_buf_.clear();
            return std::nullopt;
        }
        cmd_settings_sent_ = !config_needs_seed_ && parsed.value("type", "") != "error";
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
    if (state) {
        state->active_ = true;
    }
    trackIC(ic, state);
    ic->statusArea().addAction(StatusGroup::InputMethod, &cloudPinyinAction_);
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
    ic->statusArea().removeAction(&cloudPinyinAction_);
    if (state) {
        state->active_ = false;
        state->composing_ = false;
        state->has_cached_bottom_y_ = false;
        state->last_wayland_cursor_.reset();
        const uint64_t topSeq = std::max(state->last_seq_, state->req_seq_);
        state->last_seq_ = (topSeq < UINT64_MAX) ? (topSeq + 1) : UINT64_MAX;
        state->req_seq_ = state->last_seq_;
    }

    const char *reason =
        (state && state->key_reply_lost_) ? "reset" :
        (event.type() == EventType::InputContextSwitchInputMethod)
            ? "switch_im"
            : "focus_out";

    nlohmann::json req{
        {"type", "reset"},
        {"ic", uuidHex},
        {"reason", reason},
    };
    if (state) req["seq"] = state->req_seq_;
    auto replyOpt = sendCommand(req);

    clearPanelUI(ic);

    if (replyOpt && jsonStringOr(*replyOpt, "type") == "ack") {
        if (state) state->key_reply_lost_ = false;
        const std::string commit = jsonStringOr(*replyOpt, "commit");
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
        state->last_wayland_cursor_.reset();
        const uint64_t topSeq = std::max(state->last_seq_, state->req_seq_);
        state->last_seq_ = (topSeq < UINT64_MAX) ? (topSeq + 1) : UINT64_MAX;
        state->req_seq_ = state->last_seq_;
    }

    nlohmann::json req{
        {"type", "reset"},
        {"ic", uuidHex},
        {"reason", "reset"},
    };
    if (state) req["seq"] = state->req_seq_;
    auto reply = sendCommand(req);
    if (state && reply && jsonStringOr(*reply, "type") == "ack") {
        state->key_reply_lost_ = false;
    }

    clearPanelUI(ic);
}

void NeximeEngine::selectCandidate(InputContext *ic, int globalIdx, const std::string &asyncId) {
    if (!ic) {
        return;
    }
    auto *state = ic->propertyFor(&factory_);
    if (!state || state->key_reply_lost_) {
        return;
    }
    state->active_ = true;
    trackIC(ic, state);

    nlohmann::json request{
        {"type", "select_candidate"},
        {"ic", state->uuid_hex_},
        {"globalIndex", globalIdx},
    };
    if (!asyncId.empty()) request["asyncId"] = asyncId;
    auto replyOpt = sendCommand(request);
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
    state->active_ = true;
    trackIC(ic, state);

    if (state->key_reply_lost_) {
        // An unacknowledged key may have changed the core's composition.
        // Fence it before sending another key, without committing raw input.
        auto resetReply = sendCommand({
            {"type", "reset"}, {"ic", state->uuid_hex_},
            {"reason", "reset"}, {"seq", state->req_seq_},
        });
        if (!resetReply || jsonStringOr(*resetReply, "type") != "ack") {
            event.filterAndAccept();
            return;
        }
        state->key_reply_lost_ = false;
        state->composing_ = false;
        clearPanelUI(ic);
    }

    const std::string frontend(ic->frontend());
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

    const uint64_t topSeq = std::max(state->req_seq_, state->last_seq_);
    state->req_seq_ = (topSeq < UINT64_MAX) ? (topSeq + 1) : UINT64_MAX;
    const uint64_t seq = state->req_seq_;

    nlohmann::json req{
        {"type", "key_event"},
        {"source", "fcitx5"},
        {"ic", state->uuid_hex_},
        {"program", ic->program()},
        {"seq", seq},
        {"sym", static_cast<uint32_t>(event.key().sym())},
        {"key", event.key().toString()},
        {"states", static_cast<uint32_t>(event.key().states())},
        {"isRelease", event.isRelease()},
        {"password", ic->capabilityFlags().test(CapabilityFlag::Password)},
        {"privateMode", ic->capabilityFlags().test(CapabilityFlag::Sensitive)},
        {"ctx", extractContext(ic, state)},
        {"forceClassicUI", config_.forceClassicUI.value()},
        {"cursor", std::move(cursorJson)},
    };

    bool sent = false;
    auto replyOpt = sendCommand(req, &sent);
    if (!replyOpt || jsonStringOr(*replyOpt, "type") != "key_reply" ||
        extractSeq(*replyOpt).value_or(0) < seq) {
        if (sent || state->composing_) {
            state->key_reply_lost_ = true;
            state->last_seq_ = seq;
            event.filterAndAccept();
        } else {
            trackPassthroughKey(state, event);
        }
        state->has_cached_bottom_y_ = false;
        return;
    }

    applyKeyReply(ic, state, *replyOpt);
    if (!state->composing_) {
        state->has_cached_bottom_y_ = false;
    }

    if (jsonBoolOr(*replyOpt, "handled", false)) {
        event.filterAndAccept();
    } else {
        trackPassthroughKey(state, event);
    }
}

void NeximeEngine::eventStreamLoop() {
    auto waitReconnect = [this](uint64_t prevGen) {
        std::unique_lock<std::mutex> lk(evt_mu_);
        stop_cv_.wait_for(lk, std::chrono::milliseconds(500),
                          [this, prevGen]() {
                              return stop_.load() ||
                                     evt_config_gen_ != prevGen;
                          });
    };

    while (!stop_.load()) {
        std::string sockPath;
        uint64_t gen = 0;
        {
            std::lock_guard<std::mutex> lk(evt_mu_);
            sockPath = evt_target_sock_path_;
            gen = evt_config_gen_;
        }
        if (sockPath.empty()) {
            waitReconnect(gen);
            continue;
        }

        int fd = connectUnixSocket(sockPath, 200, 0);
        if (fd < 0) {
            waitReconnect(gen);
            continue;
        }

        bool timedOut = false;
        const std::string subMsg = "{\"type\":\"subscribe_events\"}\n";
        if (!sendAll(fd, subMsg, timedOut)) {
            close(fd);
            waitReconnect(gen);
            continue;
        }

        bool targetChanged = false;
        {
            std::lock_guard<std::mutex> lk(evt_mu_);
            if (stop_.load()) {
                close(fd);
                break;
            }
            if (evt_target_sock_path_ != sockPath || evt_config_gen_ != gen) {
                targetChanged = true;
            } else {
                evt_fd_ = fd;
                evt_sock_path_ = sockPath;
            }
        }
        if (targetChanged) {
            close(fd);
            continue;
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
            {
                std::lock_guard<std::mutex> lk(evt_mu_);
                if (evt_target_sock_path_ != sockPath ||
                    evt_config_gen_ != gen) {
                    targetChanged = true;
                    break;
                }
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
                    if (rxBuf.size() > kMaxFrameBytes) {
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
            evt_sock_path_.clear();
        }
        close(fd);

        if (!stop_.load() && !targetChanged) {
            waitReconnect(gen);
        }
    }
}

void NeximeEngine::handleAsyncEventLine(const std::string &line) {
    auto msg = nlohmann::json::parse(line, nullptr, false);
    if (msg.is_discarded() || !msg.is_object()) {
        return;
    }

    const std::string type = jsonStringOr(msg, "type");
    if (type == "subscribed") {
        event_dispatcher_.schedule([this, alive = alive_]() {
            if (*alive) (void)sendCommand({{"type", "fcitx_settings"}});
        });
        return;
    }

    if (type == "state_update") {
        event_dispatcher_.schedule(
            [this, alive = alive_, msg = std::move(msg)]() {
                if (!*alive) {
                    return;
                }
                const std::string icHex = jsonStringOr(msg, "ic");
                if (icHex.empty()) {
                    return;
                }
                InputContext *ic = lookupIC(icHex);
                if (!ic) {
                    return;
                }
                auto *state = ic->propertyFor(&factory_);
                if (!isIcActiveForNexime(ic, state) || state->key_reply_lost_) {
                    return;
                }
                if (auto seq = extractSeq(msg)) {
                    if (*seq < state->last_seq_) {
                        return;
                    }
                    state->last_seq_ = *seq;
                    state->req_seq_ = std::max(state->req_seq_, *seq);
                }
                applyRenderSummary(ic, state, msg);
            });
    } else if (type == "commit") {
        event_dispatcher_.schedule(
            [this, alive = alive_, msg = std::move(msg)]() {
                if (!*alive) {
                    return;
                }
                const std::string icHex = jsonStringOr(msg, "ic");
                if (icHex.empty()) {
                    return;
                }
                InputContext *ic = lookupIC(icHex);
                if (!ic) {
                    return;
                }
                auto *state = ic->propertyFor(&factory_);
                if (!isIcActiveForNexime(ic, state) || state->key_reply_lost_) {
                    return;
                }
                const std::string text = jsonStringOr(msg, "text");
                state->composing_ = false;
                state->has_cached_bottom_y_ = false;
                if (auto seq = extractSeq(msg)) {
                    state->last_seq_ = std::max(state->last_seq_, *seq);
                    state->req_seq_ = std::max(state->req_seq_, *seq);
                } else {
                    const uint64_t nextReq = (state->last_seq_ < UINT64_MAX)
                                                 ? (state->last_seq_ + 1)
                                                 : UINT64_MAX;
                    state->req_seq_ = std::max(state->req_seq_, nextReq);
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
