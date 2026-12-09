#include "nexime.h"

#include <iostream>
#include <memory>
#include <string>
#include <unistd.h>
#include <vector>

#include <fcitx-utils/event.h>
#include <fcitx/inputcontext.h>
#include <fcitx/inputcontextmanager.h>
#include <fcitx/inputmethodentry.h>
#include <fcitx/inputpanel.h>
#include <fcitx/statusarea.h>
#include <nlohmann/json.hpp>

namespace fcitx {

class TestInputContext : public InputContext {
public:
    TestInputContext(InputContextManager &manager, const std::string &program)
        : InputContext(manager, program) {
        created();
        setCapabilityFlags(CapabilityFlags{CapabilityFlag::Preedit});
        setCursorRect(Rect(420, 360, 422, 384), 1.25);
    }

    ~TestInputContext() override { destroy(); }

    const char *frontend() const override { return "wayland"; }

    std::vector<std::string> commits;
    int preeditUpdates = 0;

protected:
    void commitStringImpl(const std::string &text) override {
        commits.push_back(text);
    }
    void deleteSurroundingTextImpl(int, unsigned int) override {}
    void forwardKeyImpl(const ForwardKeyEvent &) override {}
    void updatePreeditImpl() override { ++preeditUpdates; }
};

} // namespace fcitx

int main() {
    using namespace fcitx;

    char arg0[] = "test_nexime_headless";
    char arg1[] = "--disable=all";
    char *argv[] = {arg0, arg1, nullptr};

    Instance instance(2, argv);
    auto &loop = instance.eventLoop();

    std::unique_ptr<NeximeEngine> engine;
    std::unique_ptr<InputMethodEntry> entry;
    std::unique_ptr<TestInputContext> ic;
    std::unique_ptr<EventSourceIO> stdinSource;
    std::unique_ptr<EventSourceTime> pumpTimer;
    std::string stdinBuf;

    auto inspectPanel = [&]() -> nlohmann::json {
        auto &panel = ic->inputPanel();
        nlohmann::json cands = nlohmann::json::array();
        int cursorIdx = -1;
        if (auto cl = panel.candidateList()) {
            cursorIdx = cl->cursorIndex();
            for (int i = 0; i < cl->size(); ++i) {
                const auto &w = cl->candidate(i);
                cands.push_back({
                    {"text", w.text().toString()},
                    {"comment", []<typename Word>(const Word &word) {
                         if constexpr (requires { word.comment(); }) {
                             return word.comment().toString();
                         } else {
                             return static_cast<const NeximeCandidateWord &>(word).neximeComment();
                         }
                     }(w)},
                });
            }
        }
        return nlohmann::json{
            {"uuid", icUuidHex(ic.get())},
            {"clientPreedit", panel.clientPreedit().toString()},
            {"preedit", panel.preedit().toString()},
            {"auxUp", panel.auxUp().toString()},
            {"auxDown", panel.auxDown().toString()},
            {"hasCustomCallback", []<typename Panel>(const Panel &p) -> nlohmann::json {
                 if constexpr (requires { p.customInputPanelCallback(); }) {
                     return static_cast<bool>(p.customInputPanelCallback());
                 }
                 return nullptr;
             }(panel)},
            {"hasCandidateList", static_cast<bool>(panel.candidateList())},
            {"cursorIndex", cursorIdx},
            {"candidates", cands},
            {"subMode", engine->subModeLabelImpl(*entry, *ic)},
            {"commits", ic->commits},
        };
    };

    auto initDefer = loop.addDeferEvent([&](EventSource *) {
        engine = std::make_unique<NeximeEngine>(&instance);
        entry = std::make_unique<InputMethodEntry>("nexime", "Nexime", "zh_CN",
                                                   "nexime");
        ic = std::make_unique<TestInputContext>(instance.inputContextManager(),
                                                "kitty");
        ic->focusIn();

        InputContextEvent actEv(ic.get(),
                                EventType::InputContextInputMethodActivated);
        engine->activate(*entry, actEv);

        std::cout << nlohmann::json{{"ready", true}, {"uuid", icUuidHex(ic.get())}}
                         .dump()
                  << std::endl;

        stdinSource = loop.addIOEvent(
            STDIN_FILENO, IOEventFlag::In,
            [&](EventSourceIO *, int fd, IOEventFlags) {
                char buf[4096];
                ssize_t n = read(fd, buf, sizeof(buf));
                if (n <= 0) {
                    ic.reset();
                    engine.reset();
                    instance.exit();
                    return false;
                }
                stdinBuf.append(buf, static_cast<size_t>(n));
                while (true) {
                    auto nl = stdinBuf.find('\n');
                    if (nl == std::string::npos) break;
                    std::string line = stdinBuf.substr(0, nl);
                    stdinBuf.erase(0, nl + 1);
                    if (line.empty()) continue;

                    auto cmd = nlohmann::json::parse(line, nullptr, false);
                    if (cmd.is_discarded()) continue;

                    const std::string op = cmd.value("op", "");
                    if (op == "quit") {
                        ic.reset();
                        engine.reset();
                        instance.exit();
                        return false;
                    } else if (op == "pump") {
                        uint64_t waitMs = cmd.value("ms", 80);
                        pumpTimer = loop.addTimeEvent(
                            CLOCK_MONOTONIC,
                            now(CLOCK_MONOTONIC) + waitMs * 1000ULL, 0,
                            [&](EventSourceTime *, uint64_t) {
                                std::cout << inspectPanel().dump() << std::endl;
                                return false;
                            });
                    } else if (op == "cloud_toggle") {
                        for (auto *action : ic->statusArea().actions(StatusGroup::InputMethod)) {
                            if (action->name() != "nexime-cloud-pinyin") continue;
                            action->activate(ic.get());
                            std::cout << nlohmann::json{{"cloudPinyin", action->isChecked(ic.get())}}.dump()
                                      << std::endl;
                            break;
                        }
                    } else if (op == "key") {
                        Key k(cmd.value("key", "a"));
                        KeyEvent kev(ic.get(), k, cmd.value("isRelease", false));
                        engine->keyEvent(*entry, kev);
                        auto st = inspectPanel();
                        st["filtered"] = kev.filtered();
                        st["accepted"] = kev.accepted();
                        std::cout << st.dump() << std::endl;
                    } else if (op == "select_cand") {
                        int idx = cmd.value("index", 0);
                        if (auto cl = ic->inputPanel().candidateList()) {
                            if (idx >= 0 && idx < cl->size()) {
                                cl->candidate(idx).select(ic.get());
                            }
                        }
                        std::cout << inspectPanel().dump() << std::endl;
                    } else if (op == "deactivate") {
                        const std::string evKind = cmd.value("event", "focus_out");
                        const EventType evType =
                            (evKind == "switch_im")
                                ? EventType::InputContextSwitchInputMethod
                                : EventType::InputContextFocusOut;
                        InputContextEvent ev(ic.get(), evType);
                        engine->deactivate(*entry, ev);
                        std::cout << inspectPanel().dump() << std::endl;
                    } else if (op == "set_focus") {
                        if (cmd.value("focused", true)) {
                            ic->focusIn();
                        } else {
                            ic->focusOut();
                        }
                        std::cout << inspectPanel().dump() << std::endl;
                    } else if (op == "set_surrounding") {
                        ic->setCapabilityFlags(CapabilityFlags{
                            CapabilityFlag::Preedit,
                            CapabilityFlag::SurroundingText,
                        });
                        const std::string text = cmd.value("text", "");
                        const unsigned int cursor = cmd.value("cursor", 0U);
                        ic->surroundingText().setText(text, cursor, cursor);
                        ic->updateSurroundingText();
                        std::cout << inspectPanel().dump() << std::endl;
                    } else if (op == "reset") {
                        InputContextEvent ev(ic.get(),
                                             EventType::InputContextReset);
                        engine->reset(*entry, ev);
                        std::cout << inspectPanel().dump() << std::endl;
                    }
                }
                return true;
            });
        return false;
    });

    return instance.exec();
}
