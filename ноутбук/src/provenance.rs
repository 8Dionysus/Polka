//! Opt-in read-only Studio observation bridge. Never grants new file access.
use axum::{http::{header, StatusCode},response::{IntoResponse,Response}};
use std::{os::fd::OwnedFd,path::PathBuf,time::Duration};
use tokio::process::Command;
use crate::shelf::fd_path;

pub async fn observe(fd: OwnedFd)->Response {
    let Some(bridge)=std::env::var_os("POLKA_PROVENANCE_BRIDGE").map(PathBuf::from) else {
        return (StatusCode::NOT_FOUND,"Каталог происхождения не подключён").into_response()
    };
    if !bridge.is_absolute() || !bridge.is_file() {
        return (StatusCode::SERVICE_UNAVAILABLE,"Каталог недоступен").into_response()
    }
    let mut cmd=Command::new(bridge);
    cmd.arg(fd_path(&fd)).kill_on_drop(true);
    let output=tokio::time::timeout(Duration::from_secs(3),cmd.output()).await;
    drop(fd);
    let Ok(Ok(o))=output else {
        return (StatusCode::SERVICE_UNAVAILABLE,"Каталог не ответил").into_response()
    };
    if !o.status.success() || o.stdout.len()>65536 {
        return (StatusCode::SERVICE_UNAVAILABLE,"Каталог недоступен").into_response()
    }
    let Ok(v)=serde_json::from_slice::<serde_json::Value>(&o.stdout) else {
        return (StatusCode::SERVICE_UNAVAILABLE,"Каталог недоступен").into_response()
    };
    if v.is_null() {
        return (StatusCode::NOT_FOUND,"Нет актуального паспорта").into_response()
    }
    ([(header::CONTENT_TYPE,"application/json"),(header::CACHE_CONTROL,"no-store")],o.stdout).into_response()
}
