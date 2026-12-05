use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

pub const CANCELLED_MSG: &str = "Cancelled by user";

#[derive(Default)]
struct CancelRegistry {
    active: HashMap<i64, Arc<AtomicBool>>,
    pending_cancels: VecDeque<i64>,
}

static REGISTRY: OnceLock<Mutex<CancelRegistry>> = OnceLock::new();

fn registry() -> &'static Mutex<CancelRegistry> {
    REGISTRY.get_or_init(|| Mutex::new(CancelRegistry::default()))
}

pub struct JobCancelGuard {
    job_id: i64,
    pub flag: Arc<AtomicBool>,
}

impl Drop for JobCancelGuard {
    fn drop(&mut self) {
        if self.job_id <= 0 {
            return;
        }
        if let Ok(mut reg) = registry().lock() {
            reg.active.remove(&self.job_id);
        }
    }
}

pub fn register_job(job_id: i64) -> JobCancelGuard {
    let flag = Arc::new(AtomicBool::new(false));
    if job_id <= 0 {
        return JobCancelGuard { job_id, flag };
    }
    if let Ok(mut reg) = registry().lock() {
        if let Some(pos) = reg.pending_cancels.iter().position(|&id| id == job_id) {
            reg.pending_cancels.remove(pos);
            flag.store(true, Ordering::SeqCst);
        }
        reg.active.insert(job_id, Arc::clone(&flag));
    }
    JobCancelGuard { job_id, flag }
}

pub fn cancel_job(job_id: i64) {
    if job_id <= 0 {
        return;
    }
    if let Ok(mut reg) = registry().lock() {
        if let Some(flag) = reg.active.get(&job_id) {
            flag.store(true, Ordering::SeqCst);
        } else if !reg.pending_cancels.contains(&job_id) {
            if reg.pending_cancels.len() >= 64 {
                reg.pending_cancels.pop_front();
            }
            reg.pending_cancels.push_back(job_id);
        }
    }
}

#[inline]
pub fn is_cancelled(flag: &AtomicBool) -> bool {
    flag.load(Ordering::Relaxed)
}

#[inline]
pub fn check_cancelled(flag: &AtomicBool) -> Result<(), String> {
    if is_cancelled(flag) {
        Err(CANCELLED_MSG.to_string())
    } else {
        Ok(())
    }
}

pub fn format_jni_result(res: Result<String, String>) -> String {
    match res {
        Ok(s) => format!("OK: {s}"),
        Err(e) if e == CANCELLED_MSG => format!("CANCELLED: {e}"),
        Err(e) => format!("ERR: {e}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_cancel_active_and_pending_job() {
        let guard = register_job(9001);
        assert!(!is_cancelled(&guard.flag));
        cancel_job(9001);
        assert!(is_cancelled(&guard.flag));
        assert_eq!(check_cancelled(&guard.flag), Err(CANCELLED_MSG.to_string()));
        drop(guard);

        cancel_job(9002);
        let guard2 = register_job(9002);
        assert!(is_cancelled(&guard2.flag));
        drop(guard2);
    }

    #[test]
    fn test_format_jni_result() {
        assert_eq!(format_jni_result(Ok("done".to_string())), "OK: done");
        assert_eq!(
            format_jni_result(Err(CANCELLED_MSG.to_string())),
            format!("CANCELLED: {CANCELLED_MSG}")
        );
        assert_eq!(
            format_jni_result(Err("boom".to_string())),
            "ERR: boom"
        );
    }
}
