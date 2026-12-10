#include <atomic>
#include <chrono>
#include <condition_variable>
#include <iostream>
#include <mutex>
#include <string>
#include <vector>

#include "engine/llm_next_suggest.hpp"

using namespace nexime::engine;

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                              \
    do {                                                                               \
        if (!(cond)) {                                                                 \
            std::cerr << "[FAIL] " << __FILE__ << ":" << __LINE__                      \
                      << " expected true: " << #cond << "\n";                          \
            ++g_failures;                                                              \
        }                                                                              \
    } while (0)

#define EXPECT_EQ(a, b)                                                                \
    do {                                                                               \
        auto _va = (a);                                                                \
        auto _vb = (b);                                                                \
        if (!(_va == _vb)) {                                                           \
            std::cerr << "[FAIL] " << __FILE__ << ":" << __LINE__                      \
                      << " expected " << #a << " == " << #b << "\n";                   \
            ++g_failures;                                                              \
        }                                                                              \
    } while (0)

std::string make_openai_completion(const std::string &escaped_content) {
    return "{\"id\":\"chatcmpl-test\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"" +
           escaped_content + "\"}}]}";
}

void test_url_normalization() {
    std::cout << "[TEST] NormalizeChatCompletionsUrl\n";

    auto u1 = NormalizeChatCompletionsUrl("https://api.openai.com/v1");
    EXPECT_TRUE(u1.has_value());
    EXPECT_EQ(*u1, std::string("https://api.openai.com/v1/chat/completions"));

    auto u2 = NormalizeChatCompletionsUrl("https://api.openai.com/v1/");
    EXPECT_TRUE(u2.has_value());
    EXPECT_EQ(*u2, std::string("https://api.openai.com/v1/chat/completions"));

    auto u3 = NormalizeChatCompletionsUrl("https://api.openai.com/v1/chat/completions");
    EXPECT_TRUE(u3.has_value());
    EXPECT_EQ(*u3, std::string("https://api.openai.com/v1/chat/completions"));

    auto u4 = NormalizeChatCompletionsUrl("https://api.deepseek.com");
    EXPECT_TRUE(u4.has_value());
    EXPECT_EQ(*u4, std::string("https://api.deepseek.com/v1/chat/completions"));

    auto u5 = NormalizeChatCompletionsUrl("http://127.0.0.1:11434");
    EXPECT_TRUE(u5.has_value());
    EXPECT_EQ(*u5, std::string("http://127.0.0.1:11434/v1/chat/completions"));

    auto u6 = NormalizeChatCompletionsUrl("http://localhost:8080/v1");
    EXPECT_TRUE(u6.has_value());
    EXPECT_EQ(*u6, std::string("http://localhost:8080/v1/chat/completions"));

    auto u7 = NormalizeChatCompletionsUrl("http://[::1]:11434/v1");
    EXPECT_TRUE(u7.has_value());
    EXPECT_EQ(*u7, std::string("http://[::1]:11434/v1/chat/completions"));

    auto u8 = NormalizeChatCompletionsUrl("http://192.168.1.50:8000/v1");
    EXPECT_TRUE(u8.has_value());
    EXPECT_EQ(*u8, std::string("http://192.168.1.50:8000/v1/chat/completions"));

    auto u9 = NormalizeChatCompletionsUrl("http://10.0.0.5:11434");
    EXPECT_TRUE(u9.has_value());
    EXPECT_EQ(*u9, std::string("http://10.0.0.5:11434/v1/chat/completions"));

    auto u10 = NormalizeChatCompletionsUrl("http://172.16.4.2:8080/v1");
    EXPECT_TRUE(u10.has_value());
    EXPECT_EQ(*u10, std::string("http://172.16.4.2:8080/v1/chat/completions"));

    // Reject public http, invalid schemes, credentials, control chars
    EXPECT_TRUE(!NormalizeChatCompletionsUrl("http://api.openai.com/v1").has_value());
    EXPECT_TRUE(!NormalizeChatCompletionsUrl("http://8.8.8.8:8080/v1").has_value());
    EXPECT_TRUE(!NormalizeChatCompletionsUrl("http://172.32.0.1/v1").has_value());
    EXPECT_TRUE(!NormalizeChatCompletionsUrl("http://0.0.0.0:8080/v1").has_value());
    EXPECT_TRUE(!NormalizeChatCompletionsUrl("ftp://api.openai.com/v1").has_value());
    EXPECT_TRUE(!NormalizeChatCompletionsUrl("https://user:pass@api.openai.com/v1").has_value());
    EXPECT_TRUE(!NormalizeChatCompletionsUrl("https://api.openai.com/v1\r\nBad: 1").has_value());
    EXPECT_TRUE(!NormalizeChatCompletionsUrl("").has_value());
}

void test_think_stripping_and_json_parsing() {
    std::cout << "[TEST] ParseSuggestionsFromCompletion (<think>, fences, fallback, echoes)\n";

    // 1. <think>...</think> + markdown ```json fence + JSON array
    std::string raw1 = make_openai_completion(
        "<think>\\n思考中...\\n</think>\\n```json\\n[\\\"真不错\\\", \\\"怎么样\\\", \\\"很凉快\\\"]\\n```");
    auto res1 = ParseSuggestionsFromCompletion(raw1, "今天天气", 6);
    EXPECT_EQ(res1.size(), static_cast<size_t>(3));
    if (res1.size() == 3) {
        EXPECT_EQ(res1[0], std::string("真不错"));
        EXPECT_EQ(res1[1], std::string("怎么样"));
        EXPECT_EQ(res1[2], std::string("很凉快"));
    }

    // 2. Numbered / bulleted / newline fallback
    std::string raw2 = make_openai_completion(
        "<THINK>分析上文</THINK>\\n1. 欢迎你\\n2. 大学\\n- 天气\\n• 故宫");
    auto res2 = ParseSuggestionsFromCompletion(raw2, "北京", 6);
    EXPECT_EQ(res2.size(), static_cast<size_t>(4));
    if (res2.size() == 4) {
        EXPECT_EQ(res2[0], std::string("欢迎你"));
        EXPECT_EQ(res2[1], std::string("大学"));
        EXPECT_EQ(res2[2], std::string("天气"));
        EXPECT_EQ(res2[3], std::string("故宫"));
    }

    // 3. Echo, duplicate, noise, and prefix-echo filtering
    std::string raw3 = make_openai_completion(
        "[\\\"今天天气\\\",\\\"天气\\\",\\\"今天天气真不错\\\",\\\"真不错\\\",\\\"null\\\",\\\"...\\\",\\\"作为AI无法预测\\\",\\\"挺好的\\\"]");
    auto res3 = ParseSuggestionsFromCompletion(raw3, "今天天气", 6);
    EXPECT_EQ(res3.size(), static_cast<size_t>(2));
    if (res3.size() == 2) {
        EXPECT_EQ(res3[0], std::string("真不错"));
        EXPECT_EQ(res3[1], std::string("挺好的"));
    }

    // 4. Limit enforcement & standalone punctuation suggestions ("？", "！", "……")
    std::string raw4 = "[\"一\",\"二\",\"三\",\"四\",\"五\"]";
    auto res4 = ParseSuggestionsFromCompletion(raw4, "测试", 2);
    EXPECT_EQ(res4.size(), static_cast<size_t>(2));

    std::string raw_punct = make_openai_completion("[\\\"？\\\",\\\"呢？\\\",\\\"！\\\",\\\"……\\\",\\\"，\\\"]");
    auto res_punct = ParseSuggestionsFromCompletion(raw_punct, "你在干嘛", 6);
    EXPECT_EQ(res_punct.size(), static_cast<size_t>(5));
    if (res_punct.size() == 5) {
        EXPECT_EQ(res_punct[0], std::string("？"));
        EXPECT_EQ(res_punct[1], std::string("呢？"));
        EXPECT_EQ(res_punct[2], std::string("！"));
        EXPECT_EQ(res_punct[3], std::string("……"));
        EXPECT_EQ(res_punct[4], std::string("，"));
    }
}

void test_lru_cache_and_circuit_breaker() {
    std::cout << "[TEST] LlmNextSuggester LRU cache, TTL, 2-strike circuit breaker & async cancel\n";

    int64_t fake_now_ms = 1'000'000;
    int fetch_calls = 0;
    bool fail_mode = false;
    std::string last_url;
    std::string last_api_key;

    LlmNextSuggester suggester(
        2,                   // max 2 cache entries for LRU eviction test
        10LL * 60LL * 1000LL, // 10 min TTL
        2,                   // 2-strike breaker
        2LL * 60LL * 1000LL  // 2 min cooldown
    );

    LlmSuggestConfig cfg;
    cfg.enabled = true;
    cfg.base_url = "https://api.openai.com/v1";
    cfg.api_key = "sk-win-test";
    cfg.model = "gpt-4o-mini";
    cfg.timeout_ms = 2200;
    suggester.UpdateConfig(cfg);
    suggester.SetClockForTesting([&]() { return fake_now_ms; });
    suggester.SetTransportForTesting([&](const LlmNextSuggester::HttpRequest &req,
                                         const LlmNextSuggester::CancelPredicate &should_cancel) {
        LlmNextSuggester::HttpResponse r;
        if (should_cancel && should_cancel()) {
            r.cancelled = true;
            return r;
        }
        ++fetch_calls;
        last_url = req.url;
        last_api_key = req.api_key;
        if (fail_mode) {
            r.ok = false;
            r.status_code = 500;
            return r;
        }
        r.ok = true;
        r.status_code = 200;
        r.body = make_openai_completion("[\\\"真不错\\\",\\\"怎么样\\\"]");
        return r;
    });

    // Fetch #1 -> miss
    auto r1 = suggester.FetchSuggestionsSync("今天天气");
    EXPECT_EQ(fetch_calls, 1);
    EXPECT_EQ(last_url, std::string("https://api.openai.com/v1/chat/completions"));
    EXPECT_EQ(last_api_key, std::string("sk-win-test"));
    EXPECT_EQ(r1.size(), static_cast<size_t>(2));

    // Repeat -> cache hit
    auto r2 = suggester.FetchSuggestionsSync("今天天气");
    EXPECT_EQ(fetch_calls, 1);
    EXPECT_EQ(r2.size(), static_cast<size_t>(2));

    // LRU eviction (capacity = 2)
    suggester.FetchSuggestionsSync("明天会议");
    EXPECT_EQ(fetch_calls, 2);
    // Touch "今天天气" so "明天会议" is LRU
    suggester.FetchSuggestionsSync("今天天气");
    EXPECT_EQ(fetch_calls, 2);
    suggester.FetchSuggestionsSync("后天放假");
    EXPECT_EQ(fetch_calls, 3);
    // "明天会议" was evicted
    suggester.FetchSuggestionsSync("明天会议");
    EXPECT_EQ(fetch_calls, 4);

    // Advance past 10-min TTL -> expires
    fake_now_ms += 10LL * 60LL * 1000LL + 1;
    suggester.FetchSuggestionsSync("明天会议");
    EXPECT_EQ(fetch_calls, 5);

    // 2-strike circuit breaker
    fail_mode = true;
    EXPECT_TRUE(suggester.FetchSuggestionsSync("失败一").empty());
    EXPECT_EQ(fetch_calls, 6);
    EXPECT_TRUE(!suggester.IsCircuitOpen());

    EXPECT_TRUE(suggester.FetchSuggestionsSync("失败二").empty());
    EXPECT_EQ(fetch_calls, 7);
    EXPECT_TRUE(suggester.IsCircuitOpen());

    // Blocked while circuit is open (0 network calls)
    EXPECT_TRUE(suggester.FetchSuggestionsSync("失败三").empty());
    EXPECT_EQ(fetch_calls, 7);

    // Advance 1 minute -> still open
    fake_now_ms += 60'000;
    EXPECT_TRUE(suggester.FetchSuggestionsSync("失败四").empty());
    EXPECT_EQ(fetch_calls, 7);

    // Advance past 2 minutes -> probe succeeds & closes breaker
    fake_now_ms += 60'001;
    fail_mode = false;
    auto recovered = suggester.FetchSuggestionsSync("恢复成功");
    EXPECT_EQ(fetch_calls, 8);
    EXPECT_EQ(recovered.size(), static_cast<size_t>(2));
    EXPECT_TRUE(!suggester.IsCircuitOpen());

    // Async RequestAsync + generation callback
    std::mutex cb_mu;
    std::condition_variable cb_cv;
    bool got_cb = false;
    uint64_t cb_gen = 0;
    std::vector<std::string> cb_items;

    suggester.RequestAsync(
        "异步测试",
        42,
        10,
        [&](uint64_t gen, std::vector<std::string> items, double) {
            std::lock_guard<std::mutex> lk(cb_mu);
            cb_gen = gen;
            cb_items = std::move(items);
            got_cb = true;
            cb_cv.notify_one();
        },
        6);

    {
        std::unique_lock<std::mutex> lk(cb_mu);
        EXPECT_TRUE(cb_cv.wait_for(lk, std::chrono::seconds(2), [&] { return got_cb; }));
    }
    EXPECT_EQ(cb_gen, static_cast<uint64_t>(42));
    EXPECT_EQ(cb_items.size(), static_cast<size_t>(2));
    suggester.Shutdown();
}

} // namespace

int main() {
    test_url_normalization();
    test_think_stripping_and_json_parsing();
    test_lru_cache_and_circuit_breaker();

    if (g_failures == 0) {
        std::cout << "\n[PASS] All Windows LlmNextSuggester unit tests passed!\n";
        return 0;
    }
    std::cerr << "\n[FAIL] " << g_failures << " assertion(s) failed.\n";
    return 1;
}
