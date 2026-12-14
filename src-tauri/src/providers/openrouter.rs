use super::{http, stored_api_key, Metric, Snapshot};
use serde_json::Value;

const ID: &str = "openrouter";
const NAME: &str = "OpenRouter";
pub(crate) const REJECTED_KEY: &str = "OpenRouter rejected";

pub async fn snapshot() -> Snapshot {
    match fetch().await {
        Ok(s) => s,
        Err(e) => Snapshot::error(ID, NAME, e),
    }
}

async fn fetch() -> Result<Snapshot, String> {
    // Saved key or env var first, then the key OpenCode stores if the user
    // connected OpenRouter there.
    let (key, source) = match stored_api_key("openrouter", &["OPENROUTER_API_KEY"]) {
        Some(key) => (key, "your saved key"),
        None => match super::opencode::auth_entry_key("openrouter") {
            Some(key) => (key, "the key found in OpenCode's auth.json"),
            None => {
                return Ok(Snapshot::no_credentials(
                    ID,
                    NAME,
                    "Paste an OpenRouter API key in Settings.",
                ));
            }
        },
    };

    let credits_req = http()
        .get("https://openrouter.ai/api/v1/credits")
        .bearer_auth(&key)
        .send();
    let key_req = http()
        .get("https://openrouter.ai/api/v1/key")
        .bearer_auth(&key)
        .send();
    let (credits_resp, key_resp) = tokio::join!(credits_req, key_req);

    let credits_resp = credits_resp.map_err(|e| format!("credits request: {e}"))?;
    if credits_resp.status().as_u16() == 401 {
        return Err(format!(
            "{REJECTED_KEY} {source}. Add a valid key in Settings."
        ));
    }
    if !credits_resp.status().is_success() {
        return Err(format!("credits endpoint: HTTP {}", credits_resp.status()));
    }
    let credits: Value = credits_resp.json().await.map_err(|e| format!("credits parse: {e}"))?;
    let data = credits.get("data").unwrap_or(&credits);

    let mut metrics = Vec::new();
    let total = data.get("total_credits").and_then(Value::as_f64);
    let used = data.get("total_usage").and_then(Value::as_f64);
    // Both totals are lifetime sums (all credit ever bought, all ever spent),
    // so a used/total meter reads like a draining quota. Show only what's left.
    if let (Some(total), Some(used)) = (total, used) {
        metrics.push(balance_metric(total, used));
    }

    let mut plan = None;
    if let Ok(resp) = key_resp {
        if resp.status().is_success() {
            if let Ok(info) = resp.json::<Value>().await {
                let data = info.get("data").unwrap_or(&info).clone();
                plan = data.get("is_free_tier").and_then(Value::as_bool).map(|free| {
                    if free { "Free tier".to_string() } else { "Pay as you go".to_string() }
                });
                if let (Some(limit), Some(usage)) = (
                    data.get("limit").and_then(Value::as_f64),
                    data.get("usage").and_then(Value::as_f64),
                ) {
                    if limit > 0.0 {
                        metrics.push(Metric::progress(
                            "Key limit",
                            usage / limit * 100.0,
                            Some(format!("${usage:.2} of ${limit:.2}")),
                        ));
                    }
                }
            }
        }
    }

    if metrics.is_empty() {
        return Err("no credit data in response".into());
    }
    Ok(Snapshot::ok(ID, NAME, plan, metrics))
}

fn balance_metric(total: f64, used: f64) -> Metric {
    Metric::text("Balance", format!("${:.2} left", (total - used).max(0.0)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn balance_shows_whats_left_of_lifetime_credit() {
        let m = serde_json::to_value(balance_metric(70.0, 60.91)).unwrap();
        assert_eq!(m["label"], "Balance");
        assert_eq!(m["value"], "$9.09 left");
        let overdrawn = serde_json::to_value(balance_metric(5.0, 6.0)).unwrap();
        assert_eq!(overdrawn["value"], "$0.00 left");
    }
}
