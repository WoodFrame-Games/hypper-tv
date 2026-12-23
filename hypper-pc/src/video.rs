// hypper-pc / video.rs — ffmpeg/yt-dlp -> RGB24 pipe (Windows 11, Rust 2021).
use std::io::Read;
use std::process::{Child, Command, Stdio};

#[derive(Clone)]
struct YtJob {
    ytdlp: String,
    ffmpeg: String,
    input: String,
    w: u32,
    h: u32,
    fps: f32,
    start_sec: f32,
}

pub struct VideoSource {
    ff: Child,
    yt: Option<Child>,
    size: usize,
    pub label: String,
    looping: bool,
    yt_job: Option<YtJob>,
    restarts_without_frames: u8,
}

fn kill_child(child: &mut Option<Child>) {
    if let Some(mut c) = child.take() {
        let _ = c.kill();
        let _ = c.wait();
    }
}

impl Drop for VideoSource {
    fn drop(&mut self) {
        // Child в Rust при drop не убивается — иначе ffmpeg/yt-dlp висят
        // сиротами после остановки или ошибки.
        let _ = self.ff.kill();
        let _ = self.ff.wait();
        kill_child(&mut self.yt);
    }
}

impl VideoSource {
    pub fn start(
        ffmpeg: &str,
        ytdlp: &str,
        input: &str,
        wall_w: u32,
        wall_h: u32,
        fps: f32,
        start_sec: f32,
        looping: bool,
    ) -> Result<Self, String> {
        let lower = input.to_lowercase();
        let size = (wall_w * wall_h * 3) as usize;
        // Локальный файл проверяем раньше: путь вида C:\Videos\youtube_clip.mp4
        // не должен уходить в yt-dlp.
        let is_file = std::path::Path::new(input).is_file();
        let is_url = lower.starts_with("http://") || lower.starts_with("https://");
        let is_youtube = is_url
            && (lower.contains("youtu.be/")
                || lower.contains("youtube.com/")
                || lower.contains("youtube-nocookie.com/"));
        if is_youtube {
            let job = YtJob {
                ytdlp: ytdlp.to_string(),
                ffmpeg: ffmpeg.to_string(),
                input: input.to_string(),
                w: wall_w,
                h: wall_h,
                fps,
                start_sec,
            };
            let (ff, yt) = Self::spawn_youtube(&job)?;
            return Ok(Self {
                ff,
                yt: Some(yt),
                size,
                label: input.to_string(),
                looping,
                yt_job: Some(job),
                restarts_without_frames: 0,
            });
        }
        if !(is_file || is_url) {
            return Err(format!("unsupported source: {input}"));
        }
        let mut ff = Command::new(ffmpeg);
        ff.args(["-loglevel", "error"]);
        if start_sec > 0.0 {
            ff.arg("-ss").arg(format!("{start_sec:.2}"));
        }
        if looping {
            ff.args(["-stream_loop", "-1"]);
        }
        ff.args(["-i", input, "-an"])
            .arg("-vf")
            .arg(format!("scale={wall_w}:{wall_h}:flags=neighbor,fps={fps}"))
            .args(["-f", "rawvideo", "-pix_fmt", "rgb24", "pipe:1"])
            .stdout(Stdio::piped());
        let ff = ff.spawn().map_err(|e| format!("ffmpeg: {e}"))?;
        Ok(Self {
            ff,
            yt: None,
            size,
            label: input.to_string(),
            looping,
            yt_job: None,
            restarts_without_frames: 0,
        })
    }

    pub fn read_frame(&mut self) -> Option<Vec<u8>> {
        loop {
            let mut buf = vec![0u8; self.size];
            let stdout = self.ff.stdout.as_mut()?;
            match stdout.read_exact(&mut buf) {
                Ok(()) => {
                    self.restarts_without_frames = 0;
                    return Some(buf);
                }
                Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => {
                    // YT-пайп не умеет -stream_loop: перезапускаем связку.
                    if self.looping
                        && self.yt_job.is_some()
                        && self.restarts_without_frames < 3
                        && self.restart_youtube()
                    {
                        self.restarts_without_frames += 1;
                        continue;
                    }
                    return None;
                }
                Err(_) => return None,
            }
        }
    }

    fn restart_youtube(&mut self) -> bool {
        let job = match self.yt_job.clone() {
            Some(j) => j,
            None => return false,
        };
        let _ = self.ff.kill();
        let _ = self.ff.wait();
        kill_child(&mut self.yt);
        match Self::spawn_youtube(&job) {
            Ok((ff, yt)) => {
                self.ff = ff;
                self.yt = Some(yt);
                true
            }
            Err(_) => false,
        }
    }

    fn spawn_youtube(job: &YtJob) -> Result<(Child, Child), String> {
        let mut yt = Command::new(&job.ytdlp)
            .args(["-f", "bv*[height<=720]/b", "-o", "-", &job.input])
            .stdout(Stdio::piped())
            .spawn()
            .map_err(|e| format!("yt-dlp: {e}"))?;
        let mut ff_cmd = Command::new(&job.ffmpeg);
        ff_cmd.args(["-loglevel", "error", "-i", "pipe:0", "-an"]);
        if job.start_sec > 0.0 {
            // На пайпе -ss до -i не работает: только после входа (медленный seek,
            // ffmpeg отбрасывает начало до нужной секунды).
            ff_cmd.arg("-ss").arg(format!("{:.2}", job.start_sec));
        }
        ff_cmd
            .arg("-vf")
            .arg(format!(
                "scale={}:{}:flags=neighbor,fps={}",
                job.w, job.h, job.fps
            ))
            .args(["-f", "rawvideo", "-pix_fmt", "rgb24", "pipe:1"])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped());
        let mut ff = match ff_cmd.spawn() {
            Ok(c) => c,
            Err(e) => {
                let mut yto = Some(yt);
                kill_child(&mut yto);
                return Err(format!("ffmpeg: {e}"));
            }
        };
        let (src, dst) = match (yt.stdout.take(), ff.stdin.take()) {
            (Some(s), Some(d)) => (s, d),
            _ => {
                let mut yto = Some(yt);
                kill_child(&mut yto);
                let _ = ff.kill();
                let _ = ff.wait();
                return Err("yt-dlp/ffmpeg pipes unavailable".into());
            }
        };
        let mut src = src;
        let mut dst = dst;
        std::thread::spawn(move || {
            let _ = std::io::copy(&mut src, &mut dst);
        });
        Ok((ff, yt))
    }
}
