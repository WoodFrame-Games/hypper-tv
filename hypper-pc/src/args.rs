#[derive(Clone, Debug)]
pub struct Config {
    pub room: String,
    pub cols: u32,
    pub rows: u32,
    pub cell_w: u32,
    pub cell_h: u32,
    pub size: u32,
    pub fps: f32,
    pub password: String,
    pub mode: i32,
    pub max_props: i32,
    pub max_vehicles: i32,
    pub max_players: u8,
    pub url: String,
    pub ffmpeg: String,
    pub ytdlp: String,
    pub seconds: Option<u64>,
    pub start_sec: f32,
    pub nickname: String,
    pub loop_input: bool,
    pub wait_ready_secs: u32,
}

impl Default for Config {
    fn default() -> Self {
        // Same defaults as the Android app.
        Self {
            room: "HypperTV".into(),
            cols: 7,
            rows: 5,
            cell_w: 22,
            cell_h: 12,
            size: 42,
            fps: 4.0,
            password: String::new(),
            mode: 0,
            max_props: 1000,
            max_vehicles: 40,
            max_players: 10,
            url: String::new(),
            ffmpeg: "ffmpeg".into(),
            ytdlp: "yt-dlp".into(),
            seconds: None,
            start_sec: 0.0,
            nickname: "HypperPC".into(),
            loop_input: false,
            wait_ready_secs: 20,
        }
    }
}

const HELP: &str = "\
hypper-pc - video wall for Hypper (PC port of the Android app)

USAGE: hypper-pc --url <path|url> [options]

  --room NAME      room name (default HypperTV)
  --password PW    room password
  --cols N         monitors across (default 7)
  --rows N         monitors down (default 5)
  --w N            pixels per monitor X (default 22)
  --h N            pixels per monitor Y (default 12)
  --size N         text size percent (default 42)
  --fps N          frames per second (default 4)
  --seconds N      stop after N seconds (default: until the video ends)
  --start N        start the video at N seconds (default 0)
  --mode N         0 Free / 1 Private / 2 Adventure
  --max-props N    prop limit (default 1000)
  --max-vehicles N vehicle limit (default 40)
  --max-players N  player limit (default 10)
  --nick NAME      nickname in the room
  --wait N         wait for game client join+load, seconds (default 20, 0 = off)
  --loop           loop the video file (restart at end)
  --ffmpeg PATH    ffmpeg executable
  --ytdlp PATH     yt-dlp executable
";

fn need(it: &mut impl Iterator<Item = String>, key: &str) -> Result<String, String> {
    it.next().ok_or_else(|| format!("missing value for {key}"))
}

pub fn parse() -> Result<Option<Config>, String> {
    let mut cfg = Config::default();
    let mut it = std::env::args().skip(1);
    while let Some(a) = it.next() {
        match a.as_str() {
            "--help" | "-h" => {
                print!("{HELP}");
                return Ok(None);
            }
            "--room" => cfg.room = need(&mut it, &a)?,
            "--password" => cfg.password = need(&mut it, &a)?,
            "--url" => cfg.url = need(&mut it, &a)?,
            "--ffmpeg" => cfg.ffmpeg = need(&mut it, &a)?,
            "--ytdlp" => cfg.ytdlp = need(&mut it, &a)?,
            "--nick" => cfg.nickname = need(&mut it, &a)?,
            "--loop" => cfg.loop_input = true,
            "--cli" => {}
            "--cols" => cfg.cols = need(&mut it, &a)?.parse().map_err(|_| "bad --cols")?,
            "--rows" => cfg.rows = need(&mut it, &a)?.parse().map_err(|_| "bad --rows")?,
            "--w" => cfg.cell_w = need(&mut it, &a)?.parse().map_err(|_| "bad --w")?,
            "--h" => cfg.cell_h = need(&mut it, &a)?.parse().map_err(|_| "bad --h")?,
            "--size" => cfg.size = need(&mut it, &a)?.parse().map_err(|_| "bad --size")?,
            "--fps" => cfg.fps = need(&mut it, &a)?.parse().map_err(|_| "bad --fps")?,
            "--seconds" => cfg.seconds = Some(need(&mut it, &a)?.parse().map_err(|_| "bad --seconds")?),
            "--start" => cfg.start_sec = need(&mut it, &a)?.parse().map_err(|_| "bad --start")?,
            "--mode" => cfg.mode = need(&mut it, &a)?.parse().map_err(|_| "bad --mode")?,
            "--max-props" => cfg.max_props = need(&mut it, &a)?.parse().map_err(|_| "bad --max-props")?,
            "--max-vehicles" => cfg.max_vehicles = need(&mut it, &a)?.parse().map_err(|_| "bad --max-vehicles")?,
            "--max-players" => cfg.max_players = need(&mut it, &a)?.parse().map_err(|_| "bad --max-players")?,
            "--wait" => cfg.wait_ready_secs = need(&mut it, &a)?.parse().map_err(|_| "bad --wait")?,
            other => return Err(format!("unknown option {other} (try --help)")),
        }
    }
    validate(&cfg)?;
    Ok(Some(cfg))
}

fn validate(cfg: &Config) -> Result<(), String> {
    if cfg.cols == 0 || cfg.rows == 0 {
        return Err("bad wall size: cols/rows must be >= 1".into());
    }
    if cfg.cols.checked_mul(cfg.rows).map_or(true, |n| n == 0) {
        return Err(format!("bad wall size: {}x{}", cfg.cols, cfg.rows));
    }
    if cfg.cell_w == 0 || cfg.cell_h == 0 {
        return Err("bad cell size: --w/--h must be >= 1".into());
    }
    if !cfg.fps.is_finite() || cfg.fps <= 0.0 || cfg.fps > 60.0 {
        return Err(format!("bad --fps: {} (must be in (0, 60])", cfg.fps));
    }
    if !cfg.start_sec.is_finite() || cfg.start_sec < 0.0 {
        return Err(format!("bad --start: {}", cfg.start_sec));
    }
    if !(0..=2).contains(&cfg.mode) {
        return Err(format!("bad --mode: {} (0 Free / 1 Private / 2 Adventure)", cfg.mode));
    }
    if cfg.max_props <= 0 || cfg.max_vehicles < 0 {
        return Err("bad --max-props/--max-vehicles".into());
    }
    Ok(())
}
