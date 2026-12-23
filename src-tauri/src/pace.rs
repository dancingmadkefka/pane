//! Recent burn rates for every usage meter.
//!
//! Averaging over the whole quota window since its reset lets one busy
//! evening dominate the projection for days. This module keeps a short
//! rolling history of each meter in `%APPDATA%\Pane\usage_history.json` and
//! derives the rate over the last 6h / 24h / 3d, plus a "smart" pick. The
//! rates travel on the `Metric` itself, so the tray, the notifications and
//! the HTTP API (phone widget) all project from the same numbers.

use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};

use crate::providers::{self, onenewapi::store::atomic_write, Metric, Snapshot};

const MINUTE_MS: i64 = 60_000;
const HOUR_MS: i64 = 60 * MINUTE_MS;
const DAY_MS: i64 = 24 * HOUR_MS;

/// Reset times wobble between polls of one window; see capacity.rs.
const SAME_WINDOW_MS: i64 = 30 * MINUTE_MS;
/// The longest span is 3d and may reach back 1.5x that far.
const RETENTION_MS: i64 = 5 * DAY_MS;
/// Windows up to this long are judged on the last hour, inside the window.
const SHORT_WINDOW_MS: i64 = 6 * HOUR_MS;
/// Less movement than this over a span counts as not being used.
const IDLE_PCT: f64 = 0.25;
/// Some providers recompute usage a point or two downwards mid-window.
const JITTER_PCT: f64 = 5.0;

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Sample {
    pub t: i64,
    pub u: f64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub r: Option<i64>,
}

/// Usage rate over one span of recent history.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Burn {
    /// The span measured: "1h", "6h", "24h" or "3d".
    pub span: String,
    pub percent_per_hour: f64,
    /// Hours of history actually covered.
    pub hours: f64,
    pub idle: bool,
}

/// Keyed by the `paceSpan` setting: "smart", "6h", "24h", "3d". A span
/// without enough history is absent and clients use the window average.
pub type Burns = BTreeMap<String, Burn>;

type HistoryMap = HashMap<String, Vec<Sample>>;

fn path() -> PathBuf {
    providers::config_dir().join("usage_history.json")
}

fn store() -> &'static Mutex<Option<HistoryMap>> {
    static STORE: OnceLock<Mutex<Option<HistoryMap>>> = OnceLock::new();
    STORE.get_or_init(|| Mutex::new(None))
}

fn same_window(a: Option<i64>, b: Option<i64>) -> bool {
    match (a, b) {
        (None, None) => true,
        (Some(x), Some(y)) => (x - y).abs() <= SAME_WINDOW_MS,
        _ => false,
    }
}

#[derive(Debug, PartialEq)]
enum Step {
    /// Same quota window.
    Same,
    /// The quota was renewed between the two readings.
    Reset,
    /// Readings that can't be compared: another account signed in under the
    /// same card, or the provider changed the allowance.
    Break,
}

fn step(prev: &Sample, cur: &Sample, period_ms: Option<i64>) -> Step {
    let dropped = cur.u + 1.0 < prev.u;
    if same_window(prev.r, cur.r) {
        return if cur.u + JITTER_PCT < prev.u { Step::Break } else { Step::Same };
    }
    if let (Some(old), Some(new), Some(period)) = (prev.r, cur.r, period_ms) {
        let start = new - period;
        if start < prev.t - SAME_WINDOW_MS {
            return Step::Break;
        }
        // An untouched rolling window slides forward with the clock: the
        // old one neither ended nor lost any usage.
        return if dropped || start >= old - SAME_WINDOW_MS { Step::Reset } else { Step::Same };
    }
    if dropped { Step::Reset } else { Step::Same }
}

/// Rate over roughly the last `span_ms`, or None without history for at
/// least half of it. Usage before a reset inside the span still counts,
/// unless `within_window` limits the measurement to the current window.
fn measure(
    samples: &[Sample],
    end: &Sample,
    period_ms: Option<i64>,
    label: &str,
    span_ms: i64,
    within_window: bool,
) -> Option<Burn> {
    let target = end.t - span_ms;
    let from = samples
        .iter()
        .enumerate()
        .filter(|(_, s)| s.t < end.t && s.t >= end.t - span_ms * 3 / 2)
        .min_by_key(|(_, s)| (s.t - target).abs())?
        .0;

    let mut start_t = samples[from].t;
    let mut base = samples[from].u;
    let mut gained = 0.0;
    let mut prev = &samples[from];
    for cur in samples[from + 1..].iter().filter(|s| s.t < end.t).chain([end]) {
        match step(prev, cur, period_ms) {
            Step::Same => {}
            Step::Reset if !within_window => {
                gained += (prev.u - base).max(0.0);
                base = 0.0;
            }
            Step::Reset | Step::Break => {
                gained = 0.0;
                base = cur.u;
                start_t = cur.t;
            }
        }
        prev = cur;
    }
    gained += (end.u - base).max(0.0);

    let covered = end.t - start_t;
    if covered < span_ms / 2 {
        return None;
    }
    let hours = covered as f64 / HOUR_MS as f64;
    Some(Burn {
        span: label.into(),
        percent_per_hour: gained / hours,
        hours,
        idle: gained < IDLE_PCT,
    })
}

fn burns(samples: &[Sample], end: &Sample, period_ms: Option<i64>) -> Burns {
    let mut out = Burns::new();
    let Some(resets_at) = end.r else { return out };
    if period_ms.is_some_and(|p| p <= SHORT_WINDOW_MS) {
        // Longer spans don't fit in a five-hour window, so every setting
        // gets the last hour.
        if let Some(b) = measure(samples, end, period_ms, "1h", HOUR_MS, true) {
            out.extend(["smart", "6h", "24h", "3d"].map(|k| (k.to_string(), b.clone())));
        }
        return out;
    }
    for (label, span) in [("6h", 6 * HOUR_MS), ("24h", DAY_MS), ("3d", 3 * DAY_MS)] {
        if let Some(b) = measure(samples, end, period_ms, label, span, false) {
            out.insert(label.into(), b);
        }
    }
    // Smart: a quiet last six hours wins, so a burst that is over stops
    // raising alarms. Otherwise look back further the further away the
    // reset is, so one busy day doesn't set the forecast for a whole week.
    let order: &[&str] = if resets_at - end.t > 2 * DAY_MS {
        &["3d", "24h", "6h"]
    } else {
        &["24h", "6h"]
    };
    let smart = out
        .get("6h")
        .filter(|b| b.idle)
        .or_else(|| order.iter().find_map(|k| out.get(*k)))
        .cloned();
    if let Some(b) = smart {
        out.insert("smart".into(), b);
    }
    out
}

/// Thins older samples (10 min apart after 2 h, 1 h apart after 36 h) and
/// drops expired ones. Readings on either side of a reset are kept.
fn prune(list: &mut Vec<Sample>, now_ms: i64) {
    let old = std::mem::take(list);
    for (i, s) in old.iter().enumerate() {
        let age = now_ms - s.t;
        if age > RETENTION_MS {
            continue;
        }
        let gap = match age {
            a if a > 36 * HOUR_MS => HOUR_MS,
            a if a > 2 * HOUR_MS => 10 * MINUTE_MS,
            _ => 0,
        };
        let edge = old.get(i + 1).is_some_and(|n| !same_window(s.r, n.r));
        let keep = list
            .last()
            .is_none_or(|k| edge || !same_window(k.r, s.r) || s.t - k.t >= gap);
        if keep {
            list.push(s.clone());
        }
    }
}

/// Records one live reading. Unchanged readings are kept every 10 minutes.
fn push(list: &mut Vec<Sample>, sample: Sample) -> bool {
    if let Some(last) = list.last() {
        let moved = !same_window(last.r, sample.r) || (last.u - sample.u).abs() >= 0.05;
        if sample.t <= last.t || (!moved && sample.t - last.t < 10 * MINUTE_MS) {
            return false;
        }
    }
    let now = sample.t;
    list.push(sample);
    prune(list, now);
    true
}

/// Records live readings into `map` and sets `burn` on every meter that has
/// enough history. A restored snapshot is measured up to its last live
/// reading: time without data is not idle time. True when `map` changed.
fn annotate_into(map: &mut HistoryMap, snapshots: &mut [Snapshot], now_ms: i64) -> bool {
    let mut changed = false;
    for snap in snapshots.iter_mut().filter(|s| s.status == "ok") {
        let live = !snap.stale && !snap.attempt_failed;
        // Z.ai reports two meters under one label.
        let mut seen: HashMap<String, usize> = HashMap::new();
        for m in snap.metrics.iter_mut().filter(|m| m.kind == "progress") {
            let n = seen.entry(m.label.clone()).or_insert(0);
            let key = format!("{}|{}|{}", snap.id, m.label, *n);
            *n += 1;
            m.burn.clear();
            if m.expires {
                continue;
            }
            if live {
                let Some(used) = m.used_percent.filter(|u| u.is_finite()) else { continue };
                let end = Sample { t: now_ms, u: used.clamp(0.0, 100.0), r: m.resets_at };
                let list = map.entry(key).or_default();
                changed |= push(list, end.clone());
                m.burn = burns(list, &end, m.period_ms);
            } else if let Some(list) = map.get(&key) {
                if let Some(end) = list.last().filter(|s| same_window(s.r, m.resets_at)) {
                    m.burn = burns(list, end, m.period_ms);
                }
            }
        }
    }
    let before = map.len();
    map.retain(|_, list| list.last().is_some_and(|s| now_ms - s.t <= RETENTION_MS));
    changed || map.len() != before
}

pub fn annotate(snapshots: &mut [Snapshot], now_ms: i64) {
    let mut guard = store().lock().unwrap_or_else(|e| e.into_inner());
    let map = guard.get_or_insert_with(|| {
        std::fs::read_to_string(path())
            .ok()
            .and_then(|raw| serde_json::from_str(&raw).ok())
            .unwrap_or_default()
    });
    if annotate_into(map, snapshots, now_ms) {
        let saved = serde_json::to_string(map)
            .map_err(|e| e.to_string())
            .and_then(|raw| atomic_write(&path(), &raw).map_err(|e| e.to_string()));
        if let Err(e) = saved {
            eprintln!("[pane] pace: persist failed: {e}");
        }
    }
}

/// Used percent expected at the reset if the configured recent pace holds.
/// None when the setting is "window" or there is not enough history.
pub fn projected_at_reset(m: &Metric, span: &str, now_ms: i64) -> Option<f64> {
    let burn = m.burn.get(span)?;
    let hours_left = (m.resets_at? - now_ms).max(0) as f64 / HOUR_MS as f64;
    Some(m.used_percent? + burn.percent_per_hour * hours_left)
}

#[cfg(test)]
mod tests {
    use super::*;

    const T0: i64 = 1_800_000_000_000;
    const WEEK: Option<i64> = Some(7 * DAY_MS);
    const FIVE_H: Option<i64> = Some(5 * HOUR_MS);

    fn s(hours: f64, u: f64, reset_hours: Option<f64>) -> Sample {
        let at = |h: f64| T0 + (h * HOUR_MS as f64) as i64;
        Sample { t: at(hours), u, r: reset_hours.map(at) }
    }

    /// Readings every 10 minutes from `from` to 0h, following `usage`.
    fn series(from: f64, reset: f64, usage: impl Fn(f64) -> f64) -> Vec<Sample> {
        let n = (-from * 6.0).round() as i64;
        (0..=n).map(|i| from + i as f64 / 6.0).map(|h| s(h, usage(h), Some(reset))).collect()
    }

    fn snap(id: &str, metrics: Vec<Metric>) -> Snapshot {
        Snapshot::ok(id, id, None, metrics)
    }

    fn weekly(used: f64, resets_at: i64) -> Metric {
        Metric::progress("Weekly", used, None).with_reset(Some(resets_at), WEEK)
    }

    #[test]
    fn smart_calms_down_once_a_burst_is_over() {
        // 30% burned until 12 hours ago, nothing since.
        let h = series(-24.0, 144.0, |t| if t < -12.0 { 30.0 + (t + 12.0) * 2.5 } else { 30.0 });
        let b = burns(&h, h.last().unwrap(), WEEK);
        assert!(b["smart"].idle);
        assert_eq!(b["smart"].span, "6h");
        assert!(!b["24h"].idle);
        assert!((b["24h"].percent_per_hour - 1.25).abs() < 0.01);
        assert!(!b.contains_key("3d"), "24h of history can't stand in for 3d");
    }

    #[test]
    fn smart_looks_back_further_when_the_reset_is_far_away() {
        let usage = |t: f64| if t < -24.0 { 10.0 } else { 34.0 + t };
        let far = series(-72.0, 100.0, usage);
        let b = burns(&far, far.last().unwrap(), WEEK);
        assert_eq!(b["smart"].span, "3d");
        let near = series(-72.0, 30.0, usage);
        assert_eq!(burns(&near, near.last().unwrap(), WEEK)["smart"].span, "24h");
    }

    #[test]
    fn usage_before_a_weekly_reset_still_counts() {
        // 90 -> 96 before the reset three hours ago, 0 -> 3 since.
        let mut h: Vec<Sample> = series(-15.0, -3.0, |t| 96.0 + (t + 3.0) / 2.0)
            .into_iter()
            .filter(|x| x.t < T0 - 3 * HOUR_MS)
            .collect();
        h.extend(series(-3.0, 165.0, |t| t + 3.0));
        let b = burns(&h, h.last().unwrap(), WEEK);
        assert!((b["24h"].hours - 15.0).abs() < 0.01);
        assert!((b["24h"].percent_per_hour * 15.0 - 9.0).abs() < 0.2, "{b:?}");
    }

    #[test]
    fn another_account_on_the_same_card_starts_over() {
        // The new login's window began days before the last old reading.
        let mut h = series(-10.0, 150.0, |_| 10.0);
        h.retain(|x| x.t < T0 - 2 * HOUR_MS);
        h.extend(series(-2.0, 40.0, |_| 80.0));
        assert!(burns(&h, h.last().unwrap(), WEEK).is_empty());
    }

    #[test]
    fn steps_between_readings() {
        let w = Some(100.0);
        assert_eq!(step(&s(0.0, 93.6, w), &s(0.1, 92.1, w), WEEK), Step::Same);
        assert_eq!(step(&s(0.0, 60.0, w), &s(0.1, 30.0, w), WEEK), Step::Break);
        // Weekly rollover, even when more was used than before it.
        assert_eq!(step(&s(0.0, 5.0, Some(1.0)), &s(1.5, 6.0, Some(169.0)), WEEK), Step::Reset);
        // Banked reset spent mid-week.
        assert_eq!(step(&s(0.0, 90.0, Some(80.0)), &s(0.1, 0.0, Some(168.1)), WEEK), Step::Reset);
        // Untouched window sliding with the clock.
        assert_eq!(step(&s(0.0, 1.0, Some(168.0)), &s(2.0, 1.0, Some(170.0)), WEEK), Step::Same);
        // Session window ending, then starting on first use.
        assert_eq!(step(&s(0.0, 15.0, Some(0.1)), &s(0.2, 0.0, None), FIVE_H), Step::Reset);
        assert_eq!(step(&s(0.0, 0.0, None), &s(0.2, 4.0, Some(5.0)), FIVE_H), Step::Same);
    }

    #[test]
    fn session_windows_use_the_last_hour_of_the_current_window() {
        // Quiet for two hours, then 20% in the last hour.
        let h = series(-3.0, 2.0, |t| if t < -1.0 { 10.0 } else { 30.0 + t * 20.0 });
        let b = burns(&h, h.last().unwrap(), FIVE_H);
        assert_eq!(b.len(), 4);
        assert!(b.values().all(|x| x.span == "1h"), "{b:?}");
        assert!((b["smart"].percent_per_hour - 20.0).abs() < 0.1);
        // Ten minutes into a new window there is nothing to go on yet.
        let mut fresh = series(-1.0, -0.2, |_| 50.0);
        fresh.retain(|x| x.t < T0 - 12 * MINUTE_MS);
        fresh.extend([s(-0.17, 1.0, Some(4.83)), s(0.0, 9.0, Some(4.83))]);
        assert!(burns(&fresh, fresh.last().unwrap(), FIVE_H).is_empty());
    }

    #[test]
    fn stale_data_is_not_idle_time() {
        let mut map = HistoryMap::new();
        let reset = T0 + 100 * HOUR_MS;
        // 1% an hour for eight hours, then the provider stops answering.
        for i in 0..=48 {
            let used = 20.0 + i as f64 / 6.0;
            annotate_into(&mut map, &mut [snap("codex", vec![weekly(used, reset)])], T0 + i * 10 * MINUTE_MS);
        }
        let recorded = map["codex|Weekly|0"].len();
        let mut late = [snap("codex", vec![weekly(28.0, reset)])];
        late[0].stale = true;
        assert!(!annotate_into(&mut map, &mut late, T0 + 20 * HOUR_MS));
        assert_eq!(map["codex|Weekly|0"].len(), recorded);
        let smart = &late[0].metrics[0].burn["smart"];
        assert!(!smart.idle);
        assert!((smart.percent_per_hour - 1.0).abs() < 0.01);
    }

    #[test]
    fn repeated_labels_keep_separate_histories() {
        let mut map = HistoryMap::new();
        let zai = || snap("zai", vec![
            Metric::progress("TOKENS_LIMIT", 0.0, None),
            Metric::progress("TOKENS_LIMIT", 55.0, None),
        ]);
        assert!(annotate_into(&mut map, &mut [zai()], T0));
        assert!(!annotate_into(&mut map, &mut [zai()], T0 + MINUTE_MS));
        assert_eq!(map["zai|TOKENS_LIMIT|0"][0].u, 0.0);
        assert_eq!(map["zai|TOKENS_LIMIT|1"][0].u, 55.0);
        // Meters that disappear are forgotten.
        assert!(annotate_into(&mut map, &mut [], T0 + RETENTION_MS + 1));
        assert!(map.is_empty());
    }

    #[test]
    fn minute_by_minute_history_stays_small_and_still_covers_three_days() {
        let reset = T0 + 200 * HOUR_MS;
        let mut list = Vec::new();
        let minutes = 5 * 24 * 60;
        for i in 0..=minutes {
            push(&mut list, Sample { t: T0 + i * MINUTE_MS, u: i as f64 / 100.0, r: Some(reset) });
        }
        assert!(list.len() < 450, "{} samples", list.len());
        let b = burns(&list, list.last().unwrap(), WEEK);
        assert!((b["3d"].hours - 72.0).abs() < 1.0);
        assert!((b["3d"].percent_per_hour - 0.6).abs() < 0.01);
        assert!((b["6h"].percent_per_hour - 0.6).abs() < 0.01);
    }
}
