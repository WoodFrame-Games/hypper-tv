use hypper_rust::client::{event_actor, event_int, Photon, HOST, PORT};
use std::time::{Duration, Instant};

use crate::args::Config;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::OnceLock;

static LOG: OnceLock<Box<dyn Fn(String) + Send + Sync>> = OnceLock::new();
pub static STOP: AtomicBool = AtomicBool::new(false);

pub fn set_logger(f: impl Fn(String) + Send + Sync + 'static) {
    let _ = LOG.set(Box::new(f));
}

pub fn emit(s: String) {
    match LOG.get() {
        Some(f) => f(s),
        None => println!("{s}"),
    }
}

macro_rules! log {
    ($($a:tt)*) => { crate::core::emit(format!($($a)*)) };
}
use crate::video::VideoSource;

const UID: &str = "bc57d0403bb30f8d1deaba727cca5d23";
const MON_W: f32 = 1.73;
const MON_H: f32 = 1.06;
const Z: f32 = 15.0;

fn wall_pos(i: u32, cols: u32, rows: u32) -> (f32, f32) {
    let col = (i % cols) as f32;
    let row = (i / cols) as f32;
    let width = cols as f32 * MON_W;
    let x = -2.0 - width / 2.0 + MON_W / 2.0 + col * MON_W;
    let cy = 2.0 + (rows as f32 - 1.0) * MON_H / 2.0;
    let y = cy + ((rows as f32 - 1.0) / 2.0 - row) * MON_H;
    (x, y)
}

/// Допуск слияния соседних пикселей в один ран (в шагах 4-битного канала, 0..15).
const COLOR_MERGE_TOL: i16 = 1;

/// 4-битные нибблы RGB из RGB24 с временным гистерезисом (антидребезг шума).
fn frame_to_nibbles(frame: &[u8], prev: &[u8]) -> Vec<u8> {
    let n = frame.len();
    let mut cur = vec![0u8; n];
    for i in 0..n {
        let v = frame[i] >> 4;
        cur[i] = match prev.get(i) {
            Some(&p) if (v as i16 - p as i16).abs() <= COLOR_MERGE_TOL => p,
            _ => v,
        };
    }
    cur
}

/// Текст тайла из 4-битных нибблов (по 3 байта на пиксель).
/// `<color=#RGB>...</color>` закрывается при смене цвета/в конце;
/// ран тянется через '\n' (перевод строки внутри рана).
fn cell_text(nib: &[u8], ww: usize, wh: usize, x0: usize, y0: usize,
             w: u32, h: u32, size: u32) -> String {
    let mut s = String::with_capacity(4200);
    s.push_str(&format!("<size={size}%><b>"));
    let mut cur: Option<(u8, u8, u8)> = None;
    for y in 0..h as usize {
        let sy = (y0 + (h as usize - 1 - y)).min(wh - 1);
        for x in 0..w as usize {
            let gx = (x0 + (w as usize - 1 - x)).min(ww - 1);
            let i = (sy * ww + gx) * 3;
            let (r, g, b) = if i + 2 < nib.len() {
                (nib[i], nib[i + 1], nib[i + 2])
            } else {
                (0, 0, 0)
            };
            let (r, g, b) = match cur {
                Some((pr, pg, pb))
                    if (r as i16 - pr as i16).abs() <= COLOR_MERGE_TOL
                        && (g as i16 - pg as i16).abs() <= COLOR_MERGE_TOL
                        && (b as i16 - pb as i16).abs() <= COLOR_MERGE_TOL =>
                {
                    (pr, pg, pb)
                }
                _ => (r, g, b),
            };
            if cur != Some((r, g, b)) {
                if cur.is_some() {
                    s.push_str("</color>");
                }
                s.push_str(&format!("<color=#{r:X}{g:X}{b:X}>"));
                cur = Some((r, g, b));
            }
            s.push('\u{2588}');
        }
        if y + 1 < h as usize {
            s.push('\n');
        }
    }
    if cur.is_some() {
        s.push_str("</color>");
    }
    s.push_str("</b></size>");
    s
}

fn connect(host: &str, port: u16) -> Result<Photon, String> {
    for attempt in 1..=6 {
        if STOP.load(Ordering::Relaxed) {
            return Err("stopped".into());
        }
        match Photon::handshake(host, port) {
            Ok(p) => return Ok(p),
            Err(e) => {
                log!("handshake attempt {attempt}: {e}");
                std::thread::sleep(Duration::from_millis(1500));
            }
        }
    }
    Err(format!("cannot connect to {host}:{port}"))
}

/// Ждём входа игрока (event 255) и его Instantiate (event 202), иначе
/// клиент игры во время загрузки выбрасывает наши sync-события.
fn wait_for_client(g: &mut Photon, timeout_secs: u32) -> bool {
    if timeout_secs == 0 {
        log!("ожидание игрока отключено; строю стену сразу");
        return false;
    }
    let owner = g.actor.unwrap_or(1);
    let deadline = Instant::now() + Duration::from_secs(timeout_secs.min(300) as u64);
    let mut joining = None;
    log!("жду входа игрока и окончания загрузки (до {} с)", timeout_secs.min(300));
    while !STOP.load(Ordering::Relaxed) && Instant::now() < deadline {
        g.keepalive(200);
        for (mtype, data) in g.drain_backlog() {
            if mtype != 4 || data.is_empty() {
                continue;
            }
            match data[0] {
                255 => {
                    if let Some(actor) = event_actor(&data) {
                        if actor != owner {
                            joining = Some(actor);
                            log!("игрок {actor} вошёл; жду загрузки");
                        }
                    }
                }
                202 => {
                    if let (Some(actor), Some(view)) = (joining, event_int(&data, 7)) {
                        if view / 1000 == actor {
                            log!("игрок {actor} загрузил мир; строю стену");
                            return true;
                        }
                    }
                }
                _ => {}
            }
        }
    }
    if !STOP.load(Ordering::Relaxed) {
        log!("игрок не дождался; строю стену сейчас");
    }
    false
}

/// Сообщения о новых игроках после постройки стены (нужен полный resync).
fn log_room_events(g: &mut Photon, owner: u32) -> bool {
    let mut joined = false;
    for (mtype, data) in g.drain_backlog() {
        if mtype != 4 || data.is_empty() {
            continue;
        }
        if data[0] == 255 {
            if let Some(actor) = event_actor(&data) {
                if actor != owner {
                    log!("игрок {actor} подключился; состояние мониторов обновляется");
                    joined = true;
                }
            }
        } else if data[0] == 202 {
            if let Some(view) = event_int(&data, 7) {
                let actor = view / 1000;
                if actor != owner {
                    log!("игрок {actor} закончил загрузку");
                }
            }
        }
    }
    joined
}

pub fn run(cfg: Config) -> Result<(), String> {
    STOP.store(false, Ordering::Relaxed);
    let n = cfg.cols.checked_mul(cfg.rows).unwrap_or(0);
    if n == 0 || n > 1000 {
        return Err(format!("bad wall size: {n} props"));
    }
    if cfg.url.is_empty() {
        return Err("no --url given".into());
    }
    if !cfg.fps.is_finite() || cfg.fps <= 0.0 {
        return Err(format!("bad fps: {}", cfg.fps));
    }
    let wall_w = cfg.cols * cfg.cell_w;
    let wall_h = cfg.rows * cfg.cell_h;
    log!("room: {} ({}x{})", cfg.room, cfg.cols, cfg.rows);
    log!("wall: {wall_w}x{wall_h} px, {n} objects");
    let mut m = connect(HOST, PORT)?;
    let rc = m.authenticate(UID);
    log!("auth rc={rc}");
    if rc != 0 {
        return Err(format!("auth failed rc={rc}"));
    }
    m.join_lobby();
    let t_lobby = Instant::now();
    while t_lobby.elapsed() < Duration::from_millis(1200) && !STOP.load(Ordering::Relaxed) {
        m.pump(150);
        m.retransmit();
    }
    let (rc, gs, token) = m.create_room(
        &cfg.room, cfg.max_players, &cfg.password, false, cfg.mode,
        cfg.max_props, cfg.max_vehicles, &cfg.nickname,
    );
    log!("create rc={rc} gs={gs}");
    if rc != 0 || gs.is_empty() {
        return Err(format!("create failed rc={rc}"));
    }
    if STOP.load(Ordering::Relaxed) {
        return Ok(());
    }
    drop(m);
    let (gh, gp) = match gs.rsplit_once(':') {
        Some((h, p)) => (h.to_string(), p.parse().unwrap_or(PORT)),
        None => (gs.clone(), PORT),
    };
    let mut g = connect(&gh, gp)?;
    let rc = g.authenticate_token(&token);
    log!("gs auth rc={rc}");
    if rc != 0 {
        return Err(format!("gs auth failed rc={rc}"));
    }
    let (rc, _, _) = g.create_room(
        &cfg.room, cfg.max_players, &cfg.password, false, cfg.mode,
        cfg.max_props, cfg.max_vehicles, &cfg.nickname,
    );
    log!("gs create rc={rc}");
    if rc != 0 {
        return Err(format!("gs create failed rc={rc}"));
    }
    g.wait_in_room(8000);
    log!("in room, actor={:?}", g.actor);
    wait_for_client(&mut g, cfg.wait_ready_secs);
    if STOP.load(Ordering::Relaxed) {
        return Ok(());
    }
    let mut vids = Vec::with_capacity(n as usize);
    // sub_id = 801 + i должен оставаться в пределах 999 своего актора.
    let total = n.min(cfg.max_props.max(0) as u32).min(199);
    if total < n {
        log!("стена ограничена: {total}/{n} панелей (view id 801..999)");
    }
    for i in 0..total {
        if STOP.load(Ordering::Relaxed) {
            return Ok(());
        }
        if let Some(reason) = g.disconnect_reason() {
            return Err(format!("соединение потеряно: {reason}"));
        }
        let (x, y) = wall_pos(i, cfg.cols, cfg.rows);
        let vid = g.spawn_prop("Monitor", x, y, Z, 801 + i);
        log!("monitor #{i} view={vid}");
        vids.push(vid);
        g.keepalive(300);
    }
    let owner = g.actor.unwrap_or(1);
    let mut full_resync = log_room_events(&mut g, owner);

    // Видео стартуем после постройки стены: иначе ffmpeg/yt-dlp 10+ секунд
    // «стоит» в забитом пайпе и отстаёт от реального времени.
    let mut src = VideoSource::start(
        &cfg.ffmpeg, &cfg.ytdlp, &cfg.url, wall_w, wall_h, cfg.fps,
        cfg.start_sec, cfg.loop_input,
    )?;
    log!("source: {}", src.label);
    let mut frame = match src.read_frame() {
        Some(f) => f,
        None => return Err("no video frames".into()),
    };
    let period = Duration::from_secs_f32(1.0 / cfg.fps.max(0.5));
    let end = cfg.seconds.map(|s| Instant::now() + Duration::from_secs(s));
    let mut last = Instant::now();
    let mut last_refresh = Instant::now();
    let mut last_text = vec![String::new(); total as usize];
    let mut prev_nibbles: Vec<u8> = Vec::new();
    let mut sent = 0u64;
    while !STOP.load(Ordering::Relaxed) && end.map_or(true, |e| Instant::now() < e) {
        if let Some(reason) = g.disconnect_reason() {
            return Err(format!("соединение потеряно: {reason}"));
        }
        if last_refresh.elapsed() >= Duration::from_secs(10) {
            full_resync = true;
            last_refresh = Instant::now();
            log!("периодический resync стены");
        }
        let sync_all = full_resync;
        full_resync = false;
        let nibbles = frame_to_nibbles(&frame, &prev_nibbles);
        for i in 0..total {
            let col = i % cfg.cols;
            let row = i / cfg.cols;
            let (x, y) = wall_pos(i, cfg.cols, cfg.rows);
            let text = cell_text(
                &nibbles, wall_w as usize, wall_h as usize,
                (col * cfg.cell_w) as usize, (row * cfg.cell_h) as usize,
                cfg.cell_w, cfg.cell_h, cfg.size,
            );
            if sync_all || last_text[i as usize] != text {
                g.monitor_sync(vids[i as usize], x, y, Z, (0.0, 1.0, 0.0, 0.0),
                               &text, "#000000");
                last_text[i as usize] = text;
            }
            if i % 16 == 15 {
                g.keepalive(20);
                full_resync |= log_room_events(&mut g, owner);
            }
        }
        prev_nibbles = nibbles;
        sent += 1;
        g.keepalive(20);
        full_resync |= log_room_events(&mut g, owner);
        let left = period.saturating_sub(last.elapsed());
        std::thread::sleep(left);
        last = Instant::now();
        match src.read_frame() {
            Some(f) => frame = f,
            None => break,
        }
    }
    log!("done, {sent} frames");
    Ok(())
}
