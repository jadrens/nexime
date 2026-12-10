#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <unordered_map>

#include <fcitx-config/configuration.h>
#include <fcitx-config/enum.h>
#include <fcitx-config/iniparser.h>
#include <fcitx-config/option.h>
#include <wayland_public.h>
#include <fcitx-utils/eventdispatcher.h>
#include <fcitx-utils/trackableobject.h>
#include <fcitx/addonfactory.h>
#include <fcitx/action.h>
#include <fcitx/addoninstance.h>
#include <fcitx/addonmanager.h>
#include <fcitx/candidatelist.h>
#include <fcitx/inputcontext.h>
#include <fcitx/inputcontextproperty.h>
#include <fcitx/inputmethodengine.h>
#include <fcitx/instance.h>
#include <nlohmann/json.hpp>

#ifndef FCITX_ADDON_EXPORT
#define FCITX_ADDON_EXPORT __attribute__((visibility("default")))
#endif

namespace fcitx::wayland {
class ZwpInputMethodV2;
} // namespace fcitx::wayland

FCITX_ADDON_DECLARE_FUNCTION(
    WaylandIMModule, getInputMethodV2,
    fcitx::wayland::ZwpInputMethodV2 *(fcitx::InputContext *));

namespace fcitx {

template <typename Panel, typename Callback>
void setNeximeCustomPanel(Panel &panel, Callback callback) {
    if constexpr (requires { panel.setCustomInputPanelCallback(callback); }) {
        panel.setCustomInputPanelCallback(callback);
    }
}

FCITX_CONFIG_ENUM(NeximeSchema, microsoft, xiaohe, moqi, ziranma, sogou,
                  quanpin, chiboard, wubi86, wubi_pinyin, japanese);
FCITX_CONFIG_ENUM(NeximeCloudProvider, auto_, baidu, bing, google);
FCITX_CONFIG_ENUM(NeximeDevice, cpu, gpu);
FCITX_CONFIG_ENUM(NeximeScript, simplified, traditional);
FCITX_CONFIG_ENUM(NeximeLayout, horizontal, vertical, grid);

FCITX_CONFIGURATION(
    NeximeConfig,
    Option<NeximeSchema> schema{this, "Schema", "输入方案（拼音、双拼等）", NeximeSchema::microsoft};
    Option<bool> typoTolerant{this, "TypoTolerant", "邻键纠错与模糊音容错", true};
    Option<NeximeScript> outputScript{this, "OutputScript", "中文输出字形（简体 / 繁体）", NeximeScript::simplified};
    Option<NeximeLayout> layout{this, "Layout", "候选栏布局（横排 / 竖排 / 宫格）", NeximeLayout::horizontal};
    Option<int, IntConstrain> pageSize{this, "PageSize", "每页候选数量", 6, IntConstrain{3, 10}};
    Option<int, IntConstrain> uiScale{this, "UiScale", "悬浮候选栏缩放比例（%）", 100, IntConstrain{75, 150}};
    Option<bool> cloudPinyin{this, "CloudPinyin", "启用云拼音（发送拼音，不发送上下文）", true};
    Option<NeximeCloudProvider> cloudProvider{this, "CloudProvider", "云拼音供应商（自动：百度 → Bing → Google）", NeximeCloudProvider::auto_};
    Option<bool> qwenEnabled{this, "QwenEnabled", "启用本地 Qwen 异步候选", true};
    Option<NeximeDevice> qwenDevice{this, "QwenDevice", "AI 推理设备（CPU：mmap，省显存 / GPU）", NeximeDevice::cpu};
    Option<bool> asyncPlugins{this, "AsyncPlugins", "启用插件异步候选", true};
    Option<bool> llmSuggest{this, "LlmSuggest", "启用云端 AI 续写（需要配置 API）", false};
    Option<std::string> socketPath{
        this, "SocketPath",
        "Nexime Core Unix Socket (empty = auto $XDG_RUNTIME_DIR/nexime.sock)",
        ""};
    Option<bool> forceClassicUI{
        this, "ForceClassicUI",
        "Force ClassicUI popup even when WebView overlay is connected",
        false};
);

FCITX_ADDON_EXPORT std::string icUuidHex(const InputContext *ic);

class NeximeEngine;
struct WaylandConnProbe;

struct ProbedWaylandCursor {
    int x = 0;
    int y = 0;
    int w = 0;
    int h = 24;
    std::string monitor;
};

class FCITX_ADDON_EXPORT NeximeState : public InputContextProperty {
public:
    explicit NeximeState(InputContext &ic)
        : ic_(ic), uuid_hex_(icUuidHex(&ic)) {}

    InputContext &ic_;
    std::string uuid_hex_;
    std::string rolling_ctx_;
    std::string sub_mode_ = "中";
    bool active_ = false;
    bool composing_ = false;
    bool key_reply_lost_ = false;
    uint64_t last_seq_ = 0;
    uint64_t req_seq_ = 0;

    bool has_cached_bottom_y_ = false;
    int cached_bottom_y_ = 0;
    std::string cached_monitor_;
    std::optional<ProbedWaylandCursor> last_wayland_cursor_;
};

class FCITX_ADDON_EXPORT NeximeCandidateWord : public CandidateWord {
public:
    NeximeCandidateWord(NeximeEngine *engine, std::string text,
                        std::string comment, int globalIndex, std::string asyncId = {});
    void select(InputContext *inputContext) const override;
    const std::string &neximeComment() const { return comment_; }

private:
    template <typename Candidate>
    static void setNeximeCandidateComment(Candidate &candidate, const std::string &comment) {
        if constexpr (requires { candidate.setComment(Text(comment)); }) {
            if (!comment.empty()) {
                candidate.setComment(Text(comment));
            }
        }
    }

    std::string comment_;
    NeximeEngine *engine_;
    int global_index_;
    std::string async_id_;
};

class FCITX_ADDON_EXPORT NeximeEngine final : public InputMethodEngineV2 {
public:
    explicit NeximeEngine(Instance *instance);
    ~NeximeEngine() override;

    void keyEvent(const InputMethodEntry &entry, KeyEvent &keyEvent) override;
    void activate(const InputMethodEntry &entry, InputContextEvent &event) override;
    void deactivate(const InputMethodEntry &entry, InputContextEvent &event) override;
    void reset(const InputMethodEntry &entry, InputContextEvent &event) override;

    std::string subModeLabelImpl(const InputMethodEntry &entry,
                                 InputContext &ic) override;

    const Configuration *getConfig() const override { return &config_; }
    void setConfig(const RawConfig &config) override;
    void reloadConfig() override;
    void save() override;

    void selectCandidate(InputContext *ic, int globalIdx, const std::string &asyncId = {});

private:
    FCITX_ADDON_DEPENDENCY_LOADER(wayland, instance_->addonManager());
    FCITX_ADDON_DEPENDENCY_LOADER(waylandim, instance_->addonManager());

    std::string resolvedSocketPath() const;
    std::string extractContext(InputContext *ic, NeximeState *state) const;
    void appendRollingCtx(NeximeState *state, const std::string &committed);
    void trackPassthroughKey(NeximeState *state, const KeyEvent &event);

    std::optional<ProbedWaylandCursor>
    probeWaylandV2Cursor(InputContext *ic, NeximeState *state,
                         const KeyEvent &event);

    void trackIC(InputContext *ic, NeximeState *state);
    InputContext *lookupIC(const std::string &uuidHex);
    bool isIcActiveForNexime(InputContext *ic, const NeximeState *state) const;

    void clearPanelUI(InputContext *ic);
    void applyRenderSummary(InputContext *ic, NeximeState *state,
                            const nlohmann::json &msg);
    void applyKeyReply(InputContext *ic, NeximeState *state,
                       const nlohmann::json &reply);

    std::optional<nlohmann::json> sendCommand(const nlohmann::json &req,
                                             bool *sent = nullptr);
    std::optional<nlohmann::json> exchangeCommand(const nlohmann::json &req,
                                                 bool *sent = nullptr);
    bool seedConfigFromCore();
    nlohmann::json coreSettings() const;
    void eventStreamLoop();
    void handleAsyncEventLine(const std::string &line);
    void notifySocketConfigChanged();
    void updateCloudPinyinAction();

    Instance *instance_;
    EventDispatcher event_dispatcher_;
    NeximeConfig config_;
    SimpleAction cloudPinyinAction_;
    FactoryFor<NeximeState> factory_;
    std::shared_ptr<bool> alive_;

    // Main-thread only map of active InputContexts by 32-char hex UUID
    std::unordered_map<std::string, TrackableObjectReference<InputContext>> active_ics_;

    // Wayland connection cursor probes (main-thread only)
    std::unique_ptr<HandlerTableEntry<WaylandConnectionCreated>> wl_created_Slot_;
    std::unique_ptr<HandlerTableEntry<WaylandConnectionClosed>> wl_closed_slot_;
    std::unordered_map<std::string, std::unique_ptr<WaylandConnProbe>> wl_probes_;

    // Connection A: Fast synchronous command socket
    std::mutex cmd_mu_;
    int cmd_fd_ = -1;
    std::string cmd_target_sock_path_;
    std::string cmd_sock_path_;
    std::string cmd_rx_buf_;
    bool cmd_settings_sent_ = false;
    bool config_needs_seed_ = true;

    // Connection B: Background async event stream thread
    std::atomic<bool> stop_{false};
    std::mutex evt_mu_;
    std::condition_variable stop_cv_;
    int evt_fd_ = -1;
    std::string evt_target_sock_path_;
    std::string evt_sock_path_;
    uint64_t evt_config_gen_ = 0;
    std::thread evt_thread_;
};

class FCITX_ADDON_EXPORT NeximeFactory : public AddonFactory {
public:
    AddonInstance *create(AddonManager *manager) override {
        return new NeximeEngine(manager->instance());
    }
};

} // namespace fcitx
