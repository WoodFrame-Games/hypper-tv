//! JNI-обёртка над hypper-rust для Android-приложения.
//!
//! MainActivity вызывает nativeStart("<key=value;...>") и nativeStop().

use hypper_rust::client::{Photon, HOST, PORT};
use jni::objects::{JClass, JString};
use jni::JNIEnv;
use jni::JavaVM;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, Once, OnceLock};
use std::time::{Duration, Instant};

static VM: OnceLock<Arc<JavaVM>> = OnceLock::new();
/// Сколько worker-потоков сейчас живо (0 = можно стартовать новую сессию).
static ALIVE: AtomicU32 = AtomicU32::new(0);
/// Генератор id сессий: старый worker никогда не гасит новую сессию.
static NEXT_SESSION: AtomicU64 = AtomicU64::new(1);
/// Id активной сессии (0 = сессия остановлена пользователем/завершилась).
static ACTIVE_SESSION: AtomicU64 = AtomicU64::new(0);

fn session_alive(sid: u64) -> bool {
    ACTIVE_SESSION.load(Ordering::SeqCst) == sid
}

fn percent_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0usize;
    while i < b.len() {
        match b[i] {
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b'%' if i + 2 < b.len() => {
                let hex = |c: u8| -> Option<u8> {
                    match c {
                        b'0'..=b'9' => Some(c - b'0'),
                        b'a'..=b'f' => Some(c - b'a' + 10),
                        b'A'..=b'F' => Some(c - b'A' + 10),
                        _ => None,
                    }
                };
                match (hex(b[i + 1]), hex(b[i + 2])) {
                    (Some(h), Some(l)) => {
                        out.push((h << 4) | l);
                        i += 3;
                    }
                    _ => {
                        out.push(b[i]);
                        i += 1;
                    }
                }
            }
            c => {
                out.push(c);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

#[derive(Clone, Debug)]
struct Cfg {
    room: String,
    cols: u32,
    rows: u32,
    cell_w: u32,
    cell_h: u32,
    text_size: u32,
    fps: f32,
    mode: i32,
    max_players: u8,
    password: String,
    max_props: i32,
    max_vehicles: i32,
    wait_ready_secs: u32,
    pattern: bool,
    video: bool,
    cy: f32,
}

fn parse_cfg(raw: &str) -> Cfg {
    let mut c = Cfg {
        room: "PhoneTV".into(),
        cols: 7,
        rows: 5,
        cell_w: 22,
        cell_h: 12,
        text_size: 42,
        fps: 2.0,
        mode: 0,
        max_players: 10,
        password: String::new(),
        max_props: 1000,
        max_vehicles: 40,
        wait_ready_secs: 20,
        pattern: false,
        video: false,
        cy: 0.0,
    };
    for part in raw.split(';') {
        let mut it = part.splitn(2, '=');
        let k = it.next().unwrap_or("").trim();
        let v = it.next().unwrap_or("").trim();
        match k {
            // Java шлёт room/password percent-encoded (URLEncoder), чтобы ';' и '='
            // в пароле/имени комнаты не ломали разбор.
            "room" => c.room = percent_decode(v),
            "cols" => c.cols = v.parse().unwrap_or(c.cols),
            "rows" => c.rows = v.parse().unwrap_or(c.rows),
            "w" => c.cell_w = v.parse().unwrap_or(c.cell_w),
            "h" => c.cell_h = v.parse().unwrap_or(c.cell_h),
            "size" => c.text_size = v.parse().unwrap_or(c.text_size),
            "fps" => c.fps = v.parse().unwrap_or(c.fps),
            "mode" => c.mode = v.parse().unwrap_or(c.mode),
            "max" => c.max_players = v.parse().unwrap_or(c.max_players),
            "password" => c.password = percent_decode(v),
            "props" => c.max_props = v.parse().unwrap_or(c.max_props),
            "vehicles" => c.max_vehicles = v.parse().unwrap_or(c.max_vehicles),
            "wait" => c.wait_ready_secs = v.parse().unwrap_or(c.wait_ready_secs),
            "pattern" => c.pattern = v == "1" || v.eq_ignore_ascii_case("true"),
            "video" => c.video = v == "1" || v.eq_ignore_ascii_case("true"),
            "cy" => c.cy = v.parse().unwrap_or(0.0),
            _ => {}
        }
    }
    c.cols = c.cols.clamp(1, 40);
    c.rows = c.rows.clamp(1, 25);
    c.cell_w = c.cell_w.clamp(1, 64);
    c.cell_h = c.cell_h.clamp(1, 48);
    c.text_size = c.text_size.clamp(10, 200);
    c.fps = if c.fps.is_finite() {
        c.fps.clamp(0.2, 30.0)
    } else {
        2.0
    };
    c.max_players = c.max_players.clamp(1, 100);
    c.max_props = c.max_props.clamp(1, 1000);
    c.max_vehicles = c.max_vehicles.clamp(0, 40);
    c
}

/// Match Python's load gate: don't spawn until another game client has joined
/// and emitted its own Instantiate (event 202), or the user-configured timeout.
fn wait_for_game_client(g: &mut Photon, vm: &JavaVM, timeout_secs: u32, sid: u64) -> bool {
    if timeout_secs == 0 {
        log(vm, "player wait disabled; building wall immediately");
        return false;
    }
    let owner = g.actor.unwrap_or(1);
    let deadline = Instant::now() + Duration::from_secs(timeout_secs.min(300) as u64);
    let mut joining_actor = None;
    log(
        vm,
        &format!(
            "room is open; waiting for player join and load (up to {} s)",
            timeout_secs.min(300)
        ),
    );
    while session_alive(sid) && Instant::now() < deadline {
        g.keepalive(200);
        for (mtype, data) in g.drain_backlog() {
            if mtype != 4 || data.is_empty() {
                continue;
            }
            match data[0] {
                255 => {
                    if let Some(actor) = hypper_rust::client::event_actor(&data) {
                        if actor != owner {
                            joining_actor = Some(actor);
                            log(vm, &format!("player {actor} joined; waiting for load to finish"));
                        }
                    }
                }
                202 => {
                    if let (Some(actor), Some(view)) = (
                        joining_actor,
                        hypper_rust::client::event_int(&data, 7),
                    ) {
                        if view / 1000 == actor {
                            log(vm, &format!("player {actor} finished loading; building wall"));
                            return true;
                        }
                    }
                }
                _ => {}
            }
        }
    }
    if session_alive(sid) {
        log(vm, "player wait timed out; building wall now (late clients get a resync)");
    }
    false
}

/// Keep join/ready messages visible after wall construction; each following
/// frame is a complete state resync, matching the Python reference behaviour.
fn log_room_events(g: &mut Photon, vm: &JavaVM, owner: u32) -> bool {
    let mut joined = false;
    for (mtype, data) in g.drain_backlog() {
        if mtype != 4 || data.is_empty() {
            continue;
        }
        if data[0] == 255 {
            if let Some(actor) = hypper_rust::client::event_actor(&data) {
                if actor != owner {
                    log(vm, &format!("player {actor} connected; monitor state will be refreshed"));
                    joined = true;
                }
            }
        } else if data[0] == 202 {
            if let Some(view) = hypper_rust::client::event_int(&data, 7) {
                let actor = view / 1000;
                if actor != owner {
                    log(vm, &format!("player {actor} finished loading"));
                }
            }
        }
    }
    joined
}

static LOGS: Mutex<Vec<String>> = Mutex::new(Vec::new());

/// Кадр, присланный из Java (MediaMetadataRetriever): RGB24, wall_w x wall_h.
static FRAME: Mutex<Option<(usize, usize, Vec<u8>)>> = Mutex::new(None);

fn log(_vm: &JavaVM, msg: &str) {
    // В потоке, привязанном к JVM, classloader приложения не виден, поэтому
    // не зовём Java напрямую — копим строки, Java забирает их сама.
    if let Ok(mut v) = LOGS.lock() {
        v.push(msg.to_string());
        if v.len() > 500 {
            let cut = v.len() - 500;
            v.drain(0..cut);
        }
    }
}

/// Допуск слияния соседних пикселей в один ран (в шагах 4-битного канала, 0..15).
/// 1 шаг = 17/255: на стене неразличимо, а шум/градиент склеиваются в длинные раны.
const COLOR_MERGE_TOL: i16 = 1;

/// 4-битные нибблы RGB (по байту на канал, 0..15) из RGB24 с временным
/// гистерезисом: если канал изменился не больше чем на COLOR_MERGE_TOL,
/// оставляем прошлое значение (меньше мерцания и изменённых тайлов).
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

/// Текст панели из 4-битных нибблов кадра (wall_w x wall_h, по 3 байта на пиксель).
/// RLE по всему потоку: `<color=#RGB>...</color>` закрывается при смене цвета/в
/// конце, а перевод строки остаётся внутри рана — цвета на границе строк
/// склеиваются, но теги остаются корректно закрытыми (без `</color>` Unity
/// legacy-текст ломает раскраску).
fn cell_text_from_frame(
    nib: &[u8],
    wall_w: usize,
    wall_h: usize,
    x0: usize,
    y0: usize,
    w: u32,
    h: u32,
    size: u32,
) -> String {
    let mut s = String::with_capacity(4200);
    s.push_str(&format!("<size={size}%><b>"));
    let mut cur: Option<(u8, u8, u8)> = None;
    for y in 0..h as usize {
        // Monitor renders the text upside down (scale.y = -1) as well as
        // mirrored, so pre-flip the row order to keep the picture upright.
        let sy = (y0 + (h as usize - 1 - y)).min(wall_h - 1);
        for x in 0..w as usize {
            // Monitor is rotated 180° about Y, so the game mirrors its text
            // horizontally. Pre-mirror the crop to cancel that out.
            let gx = (x0 + (w as usize - 1 - x)).min(wall_w - 1);
            let i = (sy * wall_w + gx) * 3;
            let (r, g, b) = if i + 2 < nib.len() {
                (nib[i], nib[i + 1], nib[i + 2])
            } else {
                (0, 0, 0)
            };
            // Слияние с предыдущим цветом в пределах допуска (без видимой разницы).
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

/// Текст одной панели: кадр cols*rows, вырезаем cell x cell.
fn cell_text(
    wall_w: u32,
    wall_h: u32,
    x0: u32,
    y0: u32,
    w: u32,
    h: u32,
    size: u32,
) -> String {
    // Diagnostic gradient across the WHOLE wall: R grows left→right,
    // G grows top→bottom. Any tile flip/shift breaks the smooth ramp.
    let ww = wall_w.max(2) - 1;
    let hh = wall_h.max(2) - 1;
    let mut s = String::with_capacity(2400);
    s.push_str(&format!("<size={size}%>"));
    for y in 0..h {
        s.push_str("<b>");
        for x in 0..w {
            let gx = (x0 + (w - 1 - x)).min(ww);
            let gy = (y0 + (h - 1 - y)).min(hh);
            let r = (gx * 255 / ww) as u8;
            let g = (gy * 255 / hh) as u8;
            s.push_str(&format!("<color=#{r:02X}{g:02X}40>\u{2588}</color>"));
        }
        s.push_str("</b>");
        if y + 1 < h {
            s.push('\n');
        }
    }
    s.push_str("</size>");
    s
}

/// Калибровочная плитка: сплошной цвет по колонке, яркость по ряду,
/// белый квадрат в верхнем-левом углу (для проверки переворотов).
fn pattern_text(idx: u32, cols: u32, w: u32, h: u32, size: u32) -> String {
    const HUE: [(u8, u8, u8); 7] = [
        (255, 0, 0),
        (255, 128, 0),
        (255, 255, 0),
        (0, 255, 0),
        (0, 255, 255),
        (0, 0, 255),
        (255, 0, 255),
    ];
    let col = (idx % cols) as usize;
    let row = idx / cols;
    let (mut r, mut g, mut b) = HUE[col % HUE.len()];
    let dim = |c: u8, k: u32| -> u8 { ((c as u32) * k / 255).min(255) as u8 };
    let k = 255u32.saturating_sub(row * 45).max(40);
    r = dim(r, k);
    g = dim(g, k);
    b = dim(b, k);
    let mut s = String::with_capacity(2400);
    s.push_str(&format!("<size={size}%>"));
    for y in 0..h as usize {
        s.push_str("<b>");
        for x in 0..w as usize {
            // Pre-mirror like cell_text_from_frame (monitor mirrors by 180° Y).
            let mx = w as usize - 1 - x;
            // белый маркер 4x4 в верхнем-левом углу (с учётом переворота Y)
            let marker_row = y + 4 >= h as usize;
            let color = if mx < 4 && marker_row {
                "#FFF".to_string()
            } else {
                format!("#{r:02X}{g:02X}{b:02X}")
            };
            s.push_str(&format!("<color={color}>\u{2588}</color>"));
        }
        s.push_str("</b>");
        if y + 1 < h as usize {
            s.push('\n');
        }
    }
    s.push_str("</size>");
    s
}

fn worker(vm: Arc<JavaVM>, cfg: Cfg, sid: u64) {
    log(&vm, &format!("room: {} ({}x{})", cfg.room, cfg.cols, cfg.rows));

    let mut m = match Photon::handshake(HOST, PORT) {
        Ok(p) => p,
        Err(e) => {
            log(&vm, &format!("Photon connection failed: {e}"));
            return;
        }
    };
    if !session_alive(sid) {
        return;
    }
    let rc = m.authenticate("bc57d0403bb30f8d1deaba727cca5d23");
    log(&vm, &format!("auth rc={rc}"));
    if rc != 0 {
        return;
    }
    m.join_lobby();
    let t = Instant::now();
    while t.elapsed() < Duration::from_millis(1200) && session_alive(sid) {
        m.pump(150);
        m.retransmit();
    }
    let (rc, gs, token) = m.create_room(
        &cfg.room,
        cfg.max_players,
        &cfg.password,
        false,
        cfg.mode,
        cfg.max_props,
        cfg.max_vehicles,
        "Hypper TV",
    );
    log(&vm, &format!("create rc={rc} gs={gs}"));
    if rc != 0 || gs.is_empty() {
        if rc == 0 {
            log(&vm, "master did not return a game server address");
        }
        return;
    }
    if !session_alive(sid) {
        return;
    }
    // Python reference closes the Master peer before opening the GameServer
    // peer. Keeping both sockets alive can leave the Master reservation stale.
    drop(m);
    let (host, port) = match gs.rsplit_once(':') {
        Some((h, p)) => (h.to_string(), p.parse::<u16>().unwrap_or(PORT)),
        None => (gs.clone(), PORT),
    };
    let mut g = match Photon::handshake(&host, port) {
        Ok(p) => p,
        Err(e) => {
            log(&vm, &format!("GameServer connection failed: {e}"));
            return;
        }
    };
    if !session_alive(sid) {
        return;
    }
    let rc = g.authenticate_token(&token);
    log(&vm, &format!("gs auth rc={rc}"));
    if rc != 0 {
        return;
    }
    let (rc, _, _) = g.create_room(
        &cfg.room,
        cfg.max_players,
        &cfg.password,
        false,
        cfg.mode,
        cfg.max_props,
        cfg.max_vehicles,
        "Hypper TV",
    );
    if rc != 0 {
        if rc == 32766 {
            log(
                &vm,
                &format!(
                    "room \"{}\" already exists (GameIdAlreadyExists); pick another name",
                    cfg.room
                ),
            );
        } else {
            log(
                &vm,
                &format!("GameServer did not create/open the room: rc={rc}"),
            );
        }
        return;
    }
    log(&vm, &format!("in room, rc={rc} actor={:?}", g.actor));
    if !session_alive(sid) {
        return;
    }
    wait_for_game_client(&mut g, &vm, cfg.wait_ready_secs, sid);
    if !session_alive(sid) {
        return;
    }

    // If a video is configured, wait for the first decoded frame before
    // spawning the wall. Otherwise the wall would appear with the fallback
    // gradient ("палитра цветов") while the mp4 is still downloading.
    if cfg.video {
        let t0 = Instant::now();
        let mut logged = 0u64;
        loop {
            let ready = FRAME.lock().map(|f| f.is_some()).unwrap_or(false);
            if ready {
                log(&vm, &format!("video ready ({} s), building wall", t0.elapsed().as_secs()));
                break;
            }
            if !session_alive(sid) {
                return;
            }
            if t0.elapsed() > Duration::from_secs(180) {
                log(&vm, "no video after 180 s; building wall with gradient");
                break;
            }
            let s = t0.elapsed().as_secs();
            if s >= logged + 10 {
                logged = s;
                log(&vm, &format!("video loading/decoding... {s} s"));
            }
            g.keepalive(250);
        }
    }

    // 34x8 at 30% is what actually fills a Monitor on the phone: the game
    // auto-scales the text block, and at 50% only ~5 of 12 rows were visible.
    let (src_w, src_h) = (cfg.cell_w, cfg.cell_h);
    let (cw, ch) = (cfg.cell_w, cfg.cell_h);
    log(
        &vm,
        &format!(
            "expecting frame {}x{} ({}x{} panels of {}x{})",
            cfg.cols * src_w,
            cfg.rows * src_h,
            cfg.cols,
            cfg.rows,
            src_w,
            src_h
        ),
    );
    let (mon_w, mon_h) = (1.73f32, 1.06f32);
    let requested = cfg.cols.saturating_mul(cfg.rows);
    // sub_id = 800 + 1 + i должен оставаться в пределах 999 своего актора,
    // иначе view id залезает в блок следующего игрока (actor*1000 + 1000+).
    let total = requested.min(cfg.max_props as u32).min(1000).min(199);
    if total < requested {
        log(
            &vm,
            &format!(
                "wall capped: {total}/{requested} panels (view id: 801..999)"
            ),
        );
    }
    let width = cfg.cols as f32 * mon_w;
    let cx0 = -2.0;
    // Python's --cy: keep the bottom row clear of the ground.
    // At y=0.6 the game silently refuses the Monitor, so start at 1.2 m.
    let cy = if cfg.cy > 0.0 {
        cfg.cy
    } else {
        2.0 + (cfg.rows as f32 - 1.0) * mon_h / 2.0
    };
    // Python allocates sub-ids from 800: lower ids belong to the game's own
    // scene objects, so reusing them drops/overwrites monitors.
    let sub_base: u32 = 800;
    let mut vids: Vec<u32> = Vec::with_capacity(total as usize);
    for i in 0..total {
        let col = (i % cfg.cols) as f32;
        let row = (i / cfg.cols) as f32;
        let x = cx0 - width / 2.0 + mon_w / 2.0 + col * mon_w;
        // Python wall_pos(): bottom row sits at y=0.6; wall grows upwards.
        let y = cy + ((cfg.rows as f32 - 1.0) / 2.0 - row) * mon_h;
        let vid = g.spawn_prop("Monitor", x, y, 15.0, sub_base + i + 1);
        vids.push(vid);
        if i % 10 == 0 || i + 1 == total {
            log(&vm, &format!("panel {}/{} view={vid}", i + 1, total));
        }
        // Python uses a 250 ms gap: a denser burst makes the client drop the
        // tail of the Instantiate stream (last wall row never appeared).
        g.keepalive(300);
        if !session_alive(sid) {
            return;
        }
    }
    log(&vm, "wall built, streaming frames");
    let owner = g.actor.unwrap_or(1);
    let mut full_resync = log_room_events(&mut g, &vm, owner);

    let period = Duration::from_secs_f32(1.0 / cfg.fps.max(0.2));
    let mut frame: u32 = 0;
    let mut last_text = vec![String::new(); total as usize];
    let mut last_refresh = Instant::now();
    let mut prev_nibbles: Vec<u8> = Vec::new();
    while session_alive(sid) {
        if let Some(reason) = g.disconnect_reason() {
            let msg = format!("connection lost: {reason}; stopping wall");
            log(&vm, &msg);
            return;
        }
        if last_refresh.elapsed() >= Duration::from_secs(10) {
            full_resync = true;
            last_refresh = Instant::now();
            log(&vm, "periodic wall resync");
        }
        let sync_all = full_resync;
        full_resync = false;
        // Freeze one RGB frame for the entire wall cycle. Java may push the
        // next frame while this thread serializes panels; reading FRAME inside
        // the tile loop would mix pixels from two source frames.
        let frame_snapshot = FRAME.lock().ok().and_then(|guard| {
            guard
                .as_ref()
                .map(|(fw, fh, bytes)| (*fw, *fh, bytes.clone()))
        });
        if frame == 0 {
            match frame_snapshot.as_ref() {
                Some((fw, fh, _)) => log(&vm, &format!("frame in core: {fw}x{fh}")),
                None => log(&vm, "no frame in core - drawing gradient"),
            }
        }
        // 4-битные нибблы кадра с временным гистерезисом (один раз на кадр).
        let cur_nibbles: Option<Vec<u8>> = frame_snapshot
            .as_ref()
            .filter(|(fw, fh, data)| {
                *fw == (cfg.cols * src_w) as usize
                    && *fh == (cfg.rows * src_h) as usize
                    && data.len() >= fw * fh * 3
            })
            .map(|(_, _, data)| frame_to_nibbles(data, &prev_nibbles));
        let t0 = Instant::now();
        let mut synced: u32 = 0;
        for i in 0..total {
            let col = i % cfg.cols;
            let row = i / cfg.cols;
            let (text, _bg) = if cfg.pattern {
                (
                    pattern_text(i, cfg.cols, cw, ch, cfg.text_size),
                    String::new(),
                )
            } else if let Some(nib) = cur_nibbles.as_ref() {
                (
                    cell_text_from_frame(
                        nib,
                        (cfg.cols * src_w) as usize,
                        (cfg.rows * src_h) as usize,
                        (col * src_w) as usize,
                        (row * src_h) as usize,
                        cw,
                        ch,
                        cfg.text_size,
                    ),
                    String::new(),
                )
            } else {
                (
                    cell_text(
                        cfg.cols * cw,
                        cfg.rows * ch,
                        col * cw,
                        row * ch,
                        cw,
                        ch,
                        cfg.text_size,
                    ),
                    String::new(),
                )
            };
            let colf = col as f32;
            let rowf = row as f32;
            let x = cx0 - width / 2.0 + mon_w / 2.0 + colf * mon_w;
            let y = cy + ((cfg.rows as f32 - 1.0) / 2.0 - rowf) * mon_h;
            let vid = vids[i as usize];
            if sync_all || last_text[i as usize] != text {
                // Как в старом скрипте: фон панели чёрный (Monitor.Color).
                g.monitor_sync(vid, x, y, 15.0, (0.0, 1.0, 0.0, 0.0), &text, "#000000");
                last_text[i as usize] = text;
                synced += 1;
            }
            if (i + 1) % 16 == 0 {
                g.keepalive(20);
                full_resync |= log_room_events(&mut g, &vm, owner);
            }
        }
        match cur_nibbles {
            Some(nib) => prev_nibbles = nib,
            None => prev_nibbles.clear(),
        }
        frame = frame.wrapping_add(1);
        g.keepalive(20);
        full_resync |= log_room_events(&mut g, &vm, owner);
        if frame % 5 == 0 {
            log(&vm, &format!("frame {frame} sync={synced}/{total}"));
        }
        let spent = t0.elapsed();
        if spent < period {
            g.keepalive((period - spent).as_millis() as u64);
        }
    }
    log(&vm, "stopped");
}

struct SessionGuard(u64);

impl Drop for SessionGuard {
    fn drop(&mut self) {
        let _ = ACTIVE_SESSION.compare_exchange(self.0, 0, Ordering::SeqCst, Ordering::SeqCst);
        ALIVE.store(0, Ordering::SeqCst);
    }
}

static PANIC_HOOK: Once = Once::new();

#[no_mangle]
pub extern "system" fn Java_com_hypper_tv_MainActivity_nativeStart(
    mut env: JNIEnv,
    _class: JClass,
    cfg: JString,
) -> jni::sys::jboolean {
    // Второй worker поверх живого запрещён: иначе два потока строят стену
    // с одинаковыми view id и старый гасит новую сессию.
    if ALIVE
        .compare_exchange(0, 1, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return 0;
    }
    let raw: String = match env.get_string(&cfg) {
        Ok(s) => s.into(),
        Err(_) => {
            ALIVE.store(0, Ordering::SeqCst);
            return 0;
        }
    };
    let vm = match env.get_java_vm() {
        Ok(v) => v,
        Err(_) => {
            ALIVE.store(0, Ordering::SeqCst);
            return 0;
        }
    };
    let vm = Arc::new(vm);
    let _ = VM.set(vm.clone());
    if let Ok(mut frame) = FRAME.lock() {
        *frame = None;
    }
    let sid = NEXT_SESSION.fetch_add(1, Ordering::SeqCst);
    ACTIVE_SESSION.store(sid, Ordering::SeqCst);
    let cfg = parse_cfg(&raw);
    // панику в рабочем потоке ловим, иначе процесс падает целиком;
    // хук ставим один раз, чтобы не перезаписывать глобальный на каждый старт.
    PANIC_HOOK.call_once(|| {
        std::panic::set_hook(Box::new(|info| {
            if let Ok(mut v) = LOGS.lock() {
                v.push(format!("PANIC: {info}"));
            }
        }));
    });
    let spawned = std::thread::Builder::new()
        .name("hypper-worker".into())
        .spawn(move || {
            let _guard = SessionGuard(sid);
            let vm2 = vm.clone();
            let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                worker(vm2, cfg, sid)
            }));
            if res.is_err() {
                log(&vm, "worker stopped due to panic");
            }
        });
    if spawned.is_err() {
        ACTIVE_SESSION.store(0, Ordering::SeqCst);
        ALIVE.store(0, Ordering::SeqCst);
        return 0;
    }
    1
}

#[no_mangle]
pub extern "system" fn Java_com_hypper_tv_MainActivity_nativeIsRunning(
    _env: JNIEnv,
    _class: JClass,
) -> jni::sys::jboolean {
    // true, пока жив хоть один worker (в том числе завершающийся после «Стоп»).
    if ALIVE.load(Ordering::SeqCst) != 0 {
        1
    } else {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hypper_tv_MainActivity_nativePushFrame(
    env: JNIEnv,
    _class: JClass,
    data: jni::objects::JByteArray,
    w: jni::sys::jint,
    h: jni::sys::jint,
) {
    if w <= 0 || h <= 0 {
        return;
    }
    if ACTIVE_SESSION.load(Ordering::SeqCst) == 0 {
        return;
    }
    if let Ok(bytes) = env.convert_byte_array(&data) {
        if let Ok(mut g) = FRAME.lock() {
            *g = Some((w as usize, h as usize, bytes));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hypper_tv_MainActivity_nativeLogDrain(
    env: JNIEnv,
    _class: JClass,
) -> jni::sys::jstring {
    let text = {
        let mut v = match LOGS.lock() {
            Ok(v) => v,
            Err(_) => return std::ptr::null_mut(),
        };
        let out = v.join("\n");
        v.clear();
        out
    };
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hypper_tv_MainActivity_nativeStop(
    _env: JNIEnv,
    _class: JClass,
) {
    // Снимаем активную сессию; worker увидит это на ближайшей проверке
    // session_alive() и завершится, не трогая следующую сессию.
    ACTIVE_SESSION.store(0, Ordering::SeqCst);
}
