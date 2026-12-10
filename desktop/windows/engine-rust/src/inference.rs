#[derive(Clone, Debug)]
pub struct PredictionRequest {
    pub context: String,
    pub raw_pinyin: String,
    pub schema_id: String,
    pub top_k: usize,
    pub use_hybrid: bool,
    pub typo_tolerant: bool,
    pub hint_candidates: Vec<String>,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Prediction {
    pub candidates: Vec<String>,
    pub latency_ms: f64,
}

pub trait Inference: Send {
    fn wake(&mut self);
    fn predict(
        &mut self,
        request: &PredictionRequest,
        cancelled: &dyn Fn() -> bool,
    ) -> Option<Prediction>;
}
