use nexime_windows_engine::llm_next_prompt::{
    build_chat_completions_body, parse_suggestions_from_completion,
};
use serde_json::json;

#[test]
fn preserves_windows_completion_parsing_vectors() {
    let parse = |content: &str, ctx: &str| {
        let response = json!({"choices": [{"message": {"content": content}}]}).to_string();
        parse_suggestions_from_completion(&response, ctx, 6)
    };
    assert_eq!(
        parse(
            "<think>思考中</think>\n```json\n[\"真不错\", \"怎么样\", \"很凉快\"]\n```",
            "今天天气"
        ),
        ["真不错", "怎么样", "很凉快"],
    );
    assert_eq!(
        parse(
            "<THINK>分析上文</THINK>\n1. 欢迎你\n2. 大学\n- 天气\n• 故宫",
            "北京"
        ),
        ["欢迎你", "大学", "天气", "故宫"],
    );
    assert_eq!(
        parse(
            r#"["今天天气","天气","今天天气真不错","真不错","null","...","作为AI无法预测","好的,这些是候选","挺好的"]"#,
            "今天天气"
        ),
        ["真不错", "挺好的"],
    );
    assert_eq!(
        parse(r#"["？","呢？","！","……","，"]"#, "你在干嘛"),
        ["？", "呢？", "！", "……", "，"],
    );
    assert_eq!(
        parse_suggestions_from_completion(r#"["一","二","三"]"#, "测试", 2),
        ["一", "二"]
    );
}

#[test]
fn prepares_openai_request_with_model_specific_thinking_options() {
    let qwen = build_chat_completions_body("Qwen3", "北京\n", true, true);
    assert_eq!(qwen["enable_thinking"], false);
    assert_eq!(qwen["max_tokens"], 160);
    assert_eq!(qwen["messages"][1]["content"], "上文：北京\n");
    assert!(qwen["messages"][0]["content"]
        .as_str()
        .unwrap()
        .ends_with(" /no_think"));
    let reasoning = build_chat_completions_body("DeepSeek-R1", "", true, false);
    assert_eq!(reasoning["max_tokens"], 256);
    assert!(reasoning.get("enable_thinking").is_none());
}
