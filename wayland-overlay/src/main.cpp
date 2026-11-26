#include <LayerShellQt/Window>

#include <QApplication>
#include <QCommandLineOption>
#include <QCommandLineParser>
#include <QCoreApplication>
#include <QDir>
#include <QEvent>
#include <QFileInfo>
#include <QGuiApplication>
#include <QJsonDocument>
#include <QJsonObject>
#include <QMargins>
#include <QPointer>
#include <QRegion>
#include <QScreen>
#include <QSize>
#include <QTimer>
#include <QUrl>
#include <QVBoxLayout>
#include <QWebEnginePage>
#include <QWebEngineProfile>
#include <QWebEngineSettings>
#include <QWebEngineView>
#include <QWidget>
#include <QWindow>

#include <algorithm>
#include <cstdio>

namespace {

bool hasPlatformArg(int argc, char *argv[]) {
  for (int i = 1; i < argc; ++i) {
    const QByteArray arg(argv[i]);
    if (arg == "--platform" || arg == "-platform" ||
        arg.startsWith("--platform=") || arg.startsWith("-platform=")) {
      return true;
    }
  }
  return false;
}

void applyLayerShellScreen(LayerShellQt::Window *ls, QScreen *targetScreen) {
  if (!ls) {
    return;
  }
  if (targetScreen) {
#if defined(__GNUC__)
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wdeprecated-declarations"
#endif
    ls->setScreenConfiguration(LayerShellQt::Window::ScreenFromQWindow);
#if defined(__GNUC__)
#pragma GCC diagnostic pop
#endif
    ls->setWantsToBeOnActiveScreen(false);
    ls->setScreen(targetScreen);
  } else {
    ls->setWantsToBeOnActiveScreen(true);
  }
}

LayerShellQt::Window *configureLayerShell(QWidget *win,
                                          QScreen *targetScreen = nullptr) {
  (void)win->winId();
  QWindow *wh = win->windowHandle();
  if (!wh) {
    return nullptr;
  }
  if (targetScreen) {
    wh->setScreen(targetScreen);
  }

  auto *ls = LayerShellQt::Window::get(wh);
  if (!ls) {
    return nullptr;
  }

  ls->setLayer(LayerShellQt::Window::LayerOverlay);
  ls->setKeyboardInteractivity(LayerShellQt::Window::KeyboardInteractivityNone);
  ls->setAnchors(LayerShellQt::Window::Anchors(
      LayerShellQt::Window::AnchorTop | LayerShellQt::Window::AnchorLeft));
  ls->setExclusiveZone(-1);
  ls->setActivateOnShow(false);
  ls->setScope(QStringLiteral("nexime-overlay"));
  applyLayerShellScreen(ls, targetScreen);
  ls->setCloseOnDismissed(false);
  return ls;
}

struct OverlayGeometry {
  bool visible = false;
  int x = 0;
  int y = 0;
  int w = 1;
  int h = 1;
  qint64 seq = 0;
  QString screen;
};

bool parseNeximeTitle(const QString &title, OverlayGeometry &out) {
  static const QString kPrefix = QStringLiteral("NEXIME:");
  if (!title.startsWith(kPrefix)) {
    return false;
  }

  const QByteArray rawJson = title.mid(kPrefix.size()).toUtf8();
  QJsonParseError err{};
  const QJsonDocument doc = QJsonDocument::fromJson(rawJson, &err);
  if (err.error != QJsonParseError::NoError || !doc.isObject()) {
    return false;
  }

  const QJsonObject obj = doc.object();
  out.visible = obj.value(QStringLiteral("visible")).toBool(false);
  out.x = obj.value(QStringLiteral("x")).toInt(0);
  out.y = obj.value(QStringLiteral("y")).toInt(0);
  out.w = std::max(1, obj.value(QStringLiteral("w")).toInt(1));
  out.h = std::max(1, obj.value(QStringLiteral("h")).toInt(1));
  out.seq = static_cast<qint64>(obj.value(QStringLiteral("seq")).toDouble(0));
  out.screen = obj.value(QStringLiteral("screen")).toString().trimmed();
  return true;
}

QScreen *findScreenByName(const QString &screenName) {
  if (screenName.isEmpty()) {
    return nullptr;
  }
  const auto screens = QGuiApplication::screens();
  for (QScreen *s : screens) {
    if (s && s->name() == screenName) {
      return s;
    }
  }
  return nullptr;
}

class OverlayController final : public QObject {
public:
  OverlayController(QWidget *win, QWebEngineView *view, QUrl targetUrl,
                    bool selfTest)
      : QObject(win),
        win_(win),
        view_(view),
        targetUrl_(std::move(targetUrl)),
        selfTest_(selfTest) {
    win_->installEventFilter(this);
    ls_ = configureLayerShell(win_);

    retryTimer_.setSingleShot(true);
    connect(&retryTimer_, &QTimer::timeout, this, [this]() {
      if (!pageReady_) {
        view_->load(targetUrl_);
      }
    });

    connect(view_, &QWebEngineView::titleChanged, this,
            &OverlayController::onTitleChanged);
    connect(view_, &QWebEngineView::loadFinished, this,
            &OverlayController::onLoadFinished);
  }

  bool eventFilter(QObject *watched, QEvent *event) override {
    if (watched == win_ && event->type() == QEvent::WinIdChange) {
      if (win_->windowHandle()) {
        ls_ = configureLayerShell(win_, boundScreen_.data());
      }
    }
    return QObject::eventFilter(watched, event);
  }

  LayerShellQt::Window *ensureLayerShell() {
    if (!win_) {
      return nullptr;
    }
    if (!ls_ && win_->windowHandle()) {
      ls_ = configureLayerShell(win_, boundScreen_.data());
    }
    return ls_.data();
  }

  void ensureMonitorBound(const QString &screenName) {
    if (!win_ || screenName.isEmpty()) {
      return;
    }
    QScreen *targetScreen = findScreenByName(screenName);
    if (!targetScreen) {
      return;
    }

    QWindow *wh = win_->windowHandle();
    auto *ls = ensureLayerShell();
    const bool alreadyBound =
        (boundScreen_ == targetScreen) &&
        (wh && wh->screen() == targetScreen) &&
        (!ls || (!ls->wantsToBeOnActiveScreen() && ls->screen() == targetScreen));
    if (alreadyBound) {
      return;
    }

    boundScreen_ = targetScreen;
    if (ls) {
      applyLayerShellScreen(ls, targetScreen);
    }

    const bool wasVisible = win_->isVisible();
    if (wasVisible) {
      win_->hide();
    }

    (void)win_->winId();
    if (QWindow *nextWh = win_->windowHandle()) {
      nextWh->setScreen(targetScreen);
    }
    if (auto *nextLs = ensureLayerShell()) {
      applyLayerShellScreen(nextLs, targetScreen);
    }

    if (wasVisible) {
      win_->show();
    }
  }

  void applyHiddenState() {
    currentlyVisible_ = false;
    win_->setAttribute(Qt::WA_TransparentForMouseEvents, true);
    view_->setAttribute(Qt::WA_TransparentForMouseEvents, true);
    win_->setMask(QRegion(-100, -100, 1, 1));

    if (auto *ls = ensureLayerShell()) {
      ls->setMargins(QMargins(lastVisibleX_, lastVisibleY_, 0, 0));
      ls->setDesiredSize(QSize(1, 1));
    }
    win_->resize(1, 1);

    if (QWindow *wh = win_->windowHandle()) {
      wh->requestUpdate();
    }
  }

  void applyVisibleState(int x, int y, int w, int h,
                         const QString &screenName) {
    ensureMonitorBound(screenName);

    currentlyVisible_ = true;
    const int safeW = std::max(1, w);
    const int safeH = std::max(1, h);

    lastVisibleX_ = x;
    lastVisibleY_ = y;
    lastVisibleW_ = safeW;
    lastVisibleH_ = safeH;

    win_->clearMask();
    win_->setAttribute(Qt::WA_TransparentForMouseEvents, false);
    view_->setAttribute(Qt::WA_TransparentForMouseEvents, false);

    if (auto *ls = ensureLayerShell()) {
      ls->setMargins(QMargins(lastVisibleX_, lastVisibleY_, 0, 0));
      ls->setDesiredSize(QSize(safeW, safeH));
    }
    win_->resize(safeW, safeH);

    if (QWindow *wh = win_->windowHandle()) {
      wh->requestUpdate();
    }
  }

  void start() {
    applyHiddenState();
    win_->show();
    win_->setMask(QRegion(-100, -100, 1, 1));

    if (selfTest_) {
      runSelfTest();
      return;
    }

    view_->load(targetUrl_);
  }

private:
  void onTitleChanged(const QString &title) {
    OverlayGeometry geom{};
    if (!parseNeximeTitle(title, geom)) {
      return;
    }

    pageReady_ = true;
    retryDelayMs_ = 300;
    retryTimer_.stop();

    if (geom.visible) {
      applyVisibleState(geom.x, geom.y, geom.w, geom.h, geom.screen);
      if (selfTest_) {
        sawVisibleGeometry_ = true;
        lastVisibleW_ = geom.w;
        lastVisibleH_ = geom.h;
        lastVisibleX_ = geom.x;
        lastVisibleY_ = geom.y;
        maybeAdvanceSelfTest();
      }
    } else {
      applyHiddenState();
      if (selfTest_ && sawVisibleGeometry_) {
        sawHiddenAfterVisible_ = true;
        maybeAdvanceSelfTest();
      }
    }
  }

  void onLoadFinished(bool ok) {
    if (selfTest_) {
      if (!ok) {
        std::fprintf(stderr, "[nexime-overlay] self-test loadFinished(false)\n");
        QCoreApplication::exit(2);
        return;
      }
      const QString jsShow = QStringLiteral(R"JS(
        if (typeof window.__NEXIME_APPLY_STATE__ === "function") {
          window.__NEXIME_APPLY_STATE__({
            ic: "selftest",
            seq: 101,
            visible: true,
            phase: "async_done",
            latencyMs: 142,
            subMode: "中",
            schemaId: "xiaohe",
            schemaName: "小鹤",
            rawInput: "xiangfengzhinai",
            preedit: "xiang'feng'zhi'nai",
            auxUp: "",
            layout: "horizontal",
            pageSize: 5,
            page: 0,
            totalPages: 2,
            cursorInPage: 0,
            globalCursor: 0,
            totalCandidates: 6,
            candidates: [
              { id: "c0", text: "香风智乃", comment: "AI", badges: [{ text: "AI", tone: "ai" }], score: 100, source: "llm" },
              { id: "c1", text: "想疯", score: 80, source: "lex" }
            ],
            anchor: { x: 320, y: 260, cursorH: 24, screenW: 1920, screenH: 1080, scale: 1.0 }
          });
        } else {
          document.title = 'NEXIME:{"visible":true,"x":320,"y":260,"w":380,"h":86,"seq":101,"screen":""}';
        }
      )JS");
      view_->page()->runJavaScript(jsShow);
      return;
    }

    if (!ok) {
      applyHiddenState();
      pageReady_ = false;
      const int wait = retryDelayMs_;
      retryDelayMs_ = std::min(2000, retryDelayMs_ * 2);
      retryTimer_.start(wait);
    }
  }

  void runSelfTest() {
    QTimer::singleShot(8000, this, []() {
      std::fprintf(stderr, "[nexime-overlay] self-test timed out\n");
      QCoreApplication::exit(3);
    });

    if (auto *ls = ensureLayerShell()) {
      if (ls->layer() != LayerShellQt::Window::LayerOverlay ||
          ls->keyboardInteractivity() !=
              LayerShellQt::Window::KeyboardInteractivityNone ||
          ls->exclusionZone() != -1 ||
          ls->scope() != QStringLiteral("nexime-overlay")) {
        std::fprintf(stderr,
                     "[nexime-overlay] LayerShellQt contract check failed\n");
        QCoreApplication::exit(4);
        return;
      }
    }

    const QString appDir = QCoreApplication::applicationDirPath();
    const QString localPanelPath =
        QDir(appDir).filePath(QStringLiteral("../../panel-ui/dist/panel.html"));
    if (QFileInfo::exists(localPanelPath)) {
      view_->load(
          QUrl::fromLocalFile(QFileInfo(localPanelPath).absoluteFilePath()));
    } else {
      view_->setHtml(QStringLiteral(
          "<!DOCTYPE html><html><body "
          "style='background:transparent;margin:0'></body></html>"));
    }
  }

  void maybeAdvanceSelfTest() {
    if (sawVisibleGeometry_ && !sentHideInSelfTest_) {
      sentHideInSelfTest_ = true;
      QTimer::singleShot(60, this, [this]() {
        const QString jsHide = QStringLiteral(R"JS(
          if (typeof window.__NEXIME_APPLY_STATE__ === "function") {
            window.__NEXIME_APPLY_STATE__({
              ic: "selftest",
              seq: 102,
              visible: false,
              phase: "idle",
              subMode: "中",
              schemaId: "xiaohe",
              schemaName: "小鹤",
              rawInput: "",
              preedit: "",
              auxUp: "",
              layout: "horizontal",
              pageSize: 5,
              page: 0,
              totalPages: 1,
              cursorInPage: 0,
              globalCursor: 0,
              totalCandidates: 0,
              candidates: [],
              anchor: { x: 320, y: 260, cursorH: 24, screenW: 1920, screenH: 1080, scale: 1.0 }
            });
          } else {
            document.title = 'NEXIME:{"visible":false,"x":0,"y":0,"w":1,"h":1,"seq":102,"screen":""}';
          }
        )JS");
        view_->page()->runJavaScript(jsHide);
      });
      return;
    }

    if (sawVisibleGeometry_ && sawHiddenAfterVisible_) {
      auto *ls = ensureLayerShell();
      if (ls && (ls->margins().left() != lastVisibleX_ ||
                 ls->margins().top() != lastVisibleY_)) {
        std::fprintf(stderr,
                     "[nexime-overlay] hidden margin check failed: got (%d,%d) "
                     "expected (%d,%d)\n",
                     ls->margins().left(), ls->margins().top(), lastVisibleX_,
                     lastVisibleY_);
        QCoreApplication::exit(5);
        return;
      }
      std::fprintf(
          stdout,
          "[nexime-overlay] self-test PASS: platform=%s layerShell=%s "
          "visibleGeom=(%d,%d %dx%d) hiddenMargins=(%d,%d) hiddenSize=(%dx%d)\n",
          qPrintable(QGuiApplication::platformName()), ls ? "active" : "none",
          lastVisibleX_, lastVisibleY_, lastVisibleW_, lastVisibleH_,
          ls ? ls->margins().left() : lastVisibleX_,
          ls ? ls->margins().top() : lastVisibleY_,
          win_->width(), win_->height());
      std::fflush(stdout);
      QTimer::singleShot(20, qApp, []() { QCoreApplication::exit(0); });
    }
  }

  QPointer<QWidget> win_;
  QPointer<QWebEngineView> view_;
  QPointer<LayerShellQt::Window> ls_;
  QPointer<QScreen> boundScreen_;
  QUrl targetUrl_;
  bool selfTest_ = false;
  bool pageReady_ = false;
  bool currentlyVisible_ = false;
  int retryDelayMs_ = 300;
  QTimer retryTimer_;

  bool sawVisibleGeometry_ = false;
  bool sentHideInSelfTest_ = false;
  bool sawHiddenAfterVisible_ = false;
  int lastVisibleX_ = 400;
  int lastVisibleY_ = 400;
  int lastVisibleW_ = 0;
  int lastVisibleH_ = 0;
};

} // namespace

int main(int argc, char *argv[]) {
  if (!hasPlatformArg(argc, argv)) {
    qputenv("QT_QPA_PLATFORM", QByteArrayLiteral("wayland"));
  }
  qputenv("QT_WAYLAND_SHELL_INTEGRATION", QByteArrayLiteral("layer-shell"));

  const QByteArray defaultChromiumFlags = QByteArrayLiteral(
      "--renderer-process-limit=1 --disable-gpu-shader-disk-cache "
      "--disable-extensions --disable-background-networking "
      "--enable-low-end-device-mode --js-flags=--max-old-space-size=32");
  const QByteArray existingFlags = qgetenv("QTWEBENGINE_CHROMIUM_FLAGS");
  if (existingFlags.isEmpty()) {
    qputenv("QTWEBENGINE_CHROMIUM_FLAGS", defaultChromiumFlags);
  } else {
    qputenv("QTWEBENGINE_CHROMIUM_FLAGS",
            existingFlags + " " + defaultChromiumFlags);
  }

  QApplication app(argc, argv);
  QApplication::setApplicationName(QStringLiteral("nexime-overlay"));
  QApplication::setApplicationVersion(QStringLiteral("0.1.0"));
  QApplication::setQuitOnLastWindowClosed(false);

  QCommandLineParser parser;
  parser.setApplicationDescription(
      QStringLiteral("Nexime Wayland Layer-Shell Rich Candidate Overlay"));
  parser.addHelpOption();
  parser.addVersionOption();

  QCommandLineOption urlOpt(
      QStringList{QStringLiteral("u"), QStringLiteral("url")},
      QStringLiteral("Panel URL to load inside overlay WebView."),
      QStringLiteral("url"),
      QStringLiteral("http://127.0.0.1:18990/panel"));
  QCommandLineOption selfTestOpt(
      QStringLiteral("self-test"),
      QStringLiteral("Create Layer-Shell surface, verify NEXIME title geometry "
                     "bridge, and exit 0."));

  parser.addOption(urlOpt);
  parser.addOption(selfTestOpt);
  parser.process(app);

  const QUrl targetUrl = QUrl::fromUserInput(parser.value(urlOpt));
  const bool selfTest = parser.isSet(selfTestOpt);

  QWebEngineProfile profile;
  profile.setHttpCacheType(QWebEngineProfile::NoCache);
  profile.setPersistentCookiesPolicy(QWebEngineProfile::NoPersistentCookies);
  profile.setSpellCheckEnabled(false);

  QWidget container;
  container.setObjectName(QStringLiteral("neximeOverlayWindow"));
  container.setWindowFlags(Qt::FramelessWindowHint | Qt::Tool |
                           Qt::WindowDoesNotAcceptFocus);
  container.setAttribute(Qt::WA_TranslucentBackground, true);
  container.setAttribute(Qt::WA_ShowWithoutActivating, true);
  container.setAttribute(Qt::WA_AlwaysShowToolTips, false);
  container.setFocusPolicy(Qt::NoFocus);

  auto *layout = new QVBoxLayout(&container);
  layout->setContentsMargins(0, 0, 0, 0);
  layout->setSpacing(0);

  auto *view = new QWebEngineView(&container);
  auto *page = new QWebEnginePage(&profile, view);
  view->setPage(page);
  view->setAttribute(Qt::WA_TranslucentBackground, true);
  view->setAttribute(Qt::WA_ShowWithoutActivating, true);
  view->setContextMenuPolicy(Qt::NoContextMenu);
  view->setFocusPolicy(Qt::NoFocus);
  page->setBackgroundColor(Qt::transparent);
  page->settings()->setAttribute(QWebEngineSettings::ShowScrollBars, false);
  page->settings()->setAttribute(
      QWebEngineSettings::LocalContentCanAccessRemoteUrls, true);

  layout->addWidget(view);

  OverlayController controller(&container, view, targetUrl, selfTest);
  controller.start();

  return app.exec();
}
