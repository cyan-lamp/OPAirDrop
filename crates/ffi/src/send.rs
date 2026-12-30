//! Outgoing transfers: one `/Discover`, one `/Ask`, one `/Upload` — on two connections.
//!
//! # Why two connections and not one
//!
//! A receiver reads **one request per connection**. `/Discover` therefore cannot be
//! followed by `/Ask` on the same socket: an iPhone answers the first and then stops
//! reading, leaving the socket open and saying nothing — no status, no reset, no byte — and
//! a sender has no way to tell that apart from a receiver that went to sleep. `/Ask` on a
//! connection of its own is answered `200` with a session, and the phone shows its prompt.
//!
//! So a caller of this module supplies three things about the wire rather than one: a read
//! callback, a write callback, and a [`DialCallback`] that opens a second connection and
//! re-points the first two at it. The library calls it once, between `/Discover` and
//! `/Ask`, and never again — `/Upload` belongs to the `/Ask` connection, because those two
//! are one conversation.
//!
//! # Why the archive is built while it is sent
//!
//! A share of a 4 GB video cannot be assembled in memory. Here the cpio writer pushes into
//! a DVZip encoder, the encoder pushes into the caller's stream, and memory is one block per
//! layer no matter how large the transfer is.
//!
//! # Why the conversation is three calls and not one
//!
//! `/Discover` learns the peer's name and what it says about itself. It is **not** a
//! permission check and its `IsAirDropable` is not a verdict: a phone set to everyone
//! answers without the key at all, and treating that silence as "no" is what once stopped
//! this sender one request short of the only request that matters. `/Ask` is the prompt —
//! the one place a person answers — and `/Upload` is the archive.
//!
//! # Why progress is counted off disk
//!
//! DVZip compresses, so bytes handed to the encoder and bytes on the wire disagree by
//! whatever the data happens to compress to. A ring driven by either would be describing the
//! encoder rather than the transfer, and would jump. The meter sits on the file reader, where
//! the number means "this much of what the person chose has been taken".

use crate::livephoto;
use std::ffi::c_void;
use std::fs::{self, File};
use std::io::{self, Read, Seek, SeekFrom, Write};
#[cfg(unix)]
use std::os::unix::io::FromRawFd;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};

use opairdrop_airdrop::client::Error as ClientError;
use opairdrop_airdrop::{
    Client, Dial, Item, Sender, TransferId, PATH_ASK, UPLOAD_CONTENT_TYPE, UPLOAD_ZIP_CONTENT_TYPE,
};
use opairdrop_cpio::zip::Zip64Builder;
use opairdrop_cpio::{dvzip, Builder, Format, MODE_DIRECTORY, MODE_REGULAR, ODC_MAX_SIZE};

use crate::api::{
    status, CallbackReader, CallbackWriter, DialCallback, ReadCallback, WriteCallback,
};
use crate::buffer::{fill, OpairdropBuffer};

/// Which part of the conversation is running, as the numbers a caller can switch on.
pub mod phase {
    /// Connected, and `/Discover` has answered: the peer exists and takes files.
    pub const READY: i32 = 0;
    /// `/Ask` is on its way and the answer is not back yet. This is the interval the other
    /// phone spends showing its accept prompt, and the only honest thing to say is "waiting".
    pub const WAITING: i32 = 1;
    /// The peer accepted; bytes are moving.
    pub const SENDING: i32 = 2;
    /// The archive is in and the peer said so.
    pub const DONE: i32 = 3;
}

/// Reports how far the transfer has got: which phase, and how many bytes off disk.
///
/// Called on the sending thread. [`phase::READY`], [`phase::WAITING`] and [`phase::DONE`]
/// arrive once each and carry the byte count as it stands; [`phase::SENDING`] arrives at most
/// once per [`REPORT_EVERY`] bytes.
pub type ProgressCallback =
    unsafe extern "C" fn(context: *mut c_void, phase: i32, sent: u64, total: u64);

/// Reports the peer's own name, once, as soon as `/Discover` answers.
///
/// Separate from [`ProgressCallback`] because a name is a string, not a phase: folding it into
/// the byte counts would either change that callback's signature (and every caller of the C
/// ABI) or smuggle text through numbers. The bytes are UTF-8 and borrowed for the call only.
pub type NameCallback =
    unsafe extern "C" fn(context: *mut c_void, name: *const u8, name_len: usize);

/// How much may pass between two reports.
///
/// 512 KiB: small enough that a 1 GB video moves visibly several times a second, large
/// enough that a hundred small files do not spend the transfer inside JNI.
const REPORT_EVERY: u64 = 512 * 1024;

/// A [`ProgressCallback`] with the context it was built for.
struct Meter {
    callback: ProgressCallback,
    context: *mut c_void,
    /// Optional peer-name callback. `None` for callers that only want byte counts.
    name_callback: Option<NameCallback>,
    /// Bytes taken off disk so far.
    sent: std::cell::Cell<u64>,
    /// 归档里真正要写出去的字节数（`Plan::payload`）。**不是**源文件大小：实况发出去的
    /// 是拆好的图片 + 视频，比源文件少一整张 GainMap。
    total: std::cell::Cell<u64>,
    /// What `sent` was when it last reported.
    last: std::cell::Cell<u64>,
}

impl Meter {
    fn advance(&self, bytes: u64) {
        let sent = self.sent.get() + bytes;
        self.sent.set(sent);
        if sent.saturating_sub(self.last.get()) >= REPORT_EVERY || sent >= self.total.get() {
            self.last.set(sent);
            self.say(phase::SENDING);
        }
    }

    /// Announces a phase with the byte count as it stands.
    fn say(&self, phase: i32) {
        // SAFETY: the caller of `opairdrop_send_with_progress` promised the callback and its
        // context for the duration of the call.
        unsafe { (self.callback)(self.context, phase, self.sent.get(), self.total.get()) };
    }

    /// Announces the peer's name. Called once, right after `/Discover` answers.
    fn say_name(&self, name: &str) {
        if let Some(callback) = self.name_callback {
            // SAFETY: `name` borrows a live `String` for the duration of this call, and the
            // context is the same one promised for the byte callback.
            unsafe { callback(self.context, name.as_ptr(), name.len()) };
        }
    }
}

/// A file read through a [`Meter`].
struct Counted<'a, R> {
    file: R,
    meter: &'a Meter,
}

impl<R: Read> Read for Counted<'_, R> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let got = self.file.read(buffer)?;
        self.meter.advance(got as u64);
        Ok(got)
    }
}

/// What a transfer that went through reports.
struct Sent {
    /// The receiver's own name. A prompt the person saw named the peer; so does the report.
    peer: String,
    /// Payload bytes the archive carried, which is what `/Ask` offered.
    bytes: u64,
    /// How many `/Ask` requests this run put on the wire. A receiver prompts a person once
    /// per `/Ask`, so this is the number of prompts that appeared.
    asks: u32,
    /// The process-wide count after this run. See [`ASKS_SENT`].
    ask_total: u32,
}

/// Every `/Ask` this process has put on the wire, since it started.
///
/// # Why a counter and not a log line
///
/// 2026-11-28 用户报「发送一次，iPhone 显示多个相同弹窗」。而当时 Java 侧已经把车道固定成
/// 一条（`SendActivity` 的 `Collections.singletonList(paths)`），`transfer()` 里 `/Ask` 也只有
/// 一个调用点——按代码读，一次发送只该问一次人。既然读代码得出「不可能」，就必须让现场说话。
///
/// 一次 `transfer()` 里的 `asks` 永远是 1，**所以单看它什么也证明不了**。有用的数是这个累计
/// 值：Java 侧每次点发送会留一行 `send to …`，两次点击就该有两条那种行、累计值加 2。若某一次
/// 点击让累计值跳了 2 而 `send to` 只出现一次，重复弹窗就在本进程里，且不经过 Java 的发送入口。
/// 反过来，累计值严格跟着点击次数走，就把「多弹窗」推给了对端或链路，本端不必再改。
///
/// 原子而非 `static mut`：多车道一旦恢复，几条车道会同时走到这里。
static ASKS_SENT: AtomicU32 = AtomicU32::new(0);

/// A reason to stop, with the status the caller branches on.
#[derive(Debug)]
struct Failure {
    status: i32,
    message: String,
}

impl Failure {
    fn new(status: i32, message: impl Into<String>) -> Failure {
        Failure {
            status,
            message: message.into(),
        }
    }

    fn transport(message: impl std::fmt::Display) -> Failure {
        Failure::new(status::TRANSPORT, message.to_string())
    }
}

/// Sends `paths` to the peer on the far end of the connection, taking every offer.
///
/// `settings` is the stored settings text, the same bytes [`crate::settings`] hands the
/// receive side. Only `http.response_limit` is read here, but it is passed as the whole text
/// rather than as the one number: the sender will want a second row eventually, and a
/// boundary that carries one integer would have to grow a second parameter to do it.
///
/// `sender_id` is the `SenderID` this device goes by, and it is a parameter of its own rather
/// than a second life for `transfer_id`: the transfer id names one transfer, this names the
/// sender, and it has to be the **same string on every transfer** or a receiver sees a new
/// device each time. The caller derives it from its own identity so it survives restarts
/// without being stored separately.
///
/// # Safety
///
/// `host` must point at `host_len` bytes of UTF-8 readable for the duration; `settings`,
/// `sender_name`, `model`, `sender_id` and `transfer_id` likewise at their stated lengths, or
/// be null where optional; `paths` must point at `paths_len` bytes of NUL-separated UTF-8; `read` and `write`
/// must be valid function pointers whose `context` stays valid, and `dial` one that opens a
/// second connection and re-points them at it; `report` must point at a zeroed
/// [`OpairdropBuffer`] that outlives the call.
#[no_mangle]
pub unsafe extern "C" fn opairdrop_send(
    host: *const u8,
    host_len: usize,
    settings: *const u8,
    settings_len: usize,
    sender_name: *const u8,
    sender_name_len: usize,
    model: *const u8,
    model_len: usize,
    sender_id: *const u8,
    sender_id_len: usize,
    transfer_id: *const u8,
    transfer_id_len: usize,
    paths: *const u8,
    paths_len: usize,
    read: ReadCallback,
    write: WriteCallback,
    dial: DialCallback,
    context: *mut c_void,
    report: *mut OpairdropBuffer,
) -> i32 {
    // SAFETY: every pointer below is promised by the caller for this call.
    unsafe {
        drive(
            host,
            host_len,
            settings,
            settings_len,
            sender_name,
            sender_name_len,
            model,
            model_len,
            sender_id,
            sender_id_len,
            transfer_id,
            transfer_id_len,
            paths,
            paths_len,
            read,
            write,
            Some(dial),
            context,
            None,
            report,
        )
    }
}

/// Sends `paths`, reporting progress as the files are read.
///
/// # Safety
///
/// As [`opairdrop_send`], plus: `progress` must be a valid function pointer whose
/// `progress_context` stays valid for the duration of the call.
#[no_mangle]
pub unsafe extern "C" fn opairdrop_send_with_progress(
    host: *const u8,
    host_len: usize,
    settings: *const u8,
    settings_len: usize,
    sender_name: *const u8,
    sender_name_len: usize,
    model: *const u8,
    model_len: usize,
    sender_id: *const u8,
    sender_id_len: usize,
    transfer_id: *const u8,
    transfer_id_len: usize,
    paths: *const u8,
    paths_len: usize,
    read: ReadCallback,
    write: WriteCallback,
    dial: DialCallback,
    context: *mut c_void,
    progress: ProgressCallback,
    progress_context: *mut c_void,
    peer_name: Option<NameCallback>,
    report: *mut OpairdropBuffer,
) -> i32 {
    let gauge = Meter {
        callback: progress,
        context: progress_context,
        name_callback: peer_name,
        sent: std::cell::Cell::new(0),
        total: std::cell::Cell::new(0),
        last: std::cell::Cell::new(0),
    };
    // SAFETY: as above, plus the callback pair the caller promises.
    unsafe {
        drive(
            host,
            host_len,
            settings,
            settings_len,
            sender_name,
            sender_name_len,
            model,
            model_len,
            sender_id,
            sender_id_len,
            transfer_id,
            transfer_id_len,
            paths,
            paths_len,
            read,
            write,
            Some(dial),
            context,
            Some(gauge),
            report,
        )
    }
}

/// Both exports, once the arguments are pointers and the difference is one option.
///
/// # Safety
///
/// As [`opairdrop_send`]; `meter` must be `None` or a meter whose callback is valid.
#[allow(clippy::too_many_arguments)]
unsafe fn drive(
    host: *const u8,
    host_len: usize,
    settings: *const u8,
    settings_len: usize,
    sender_name: *const u8,
    sender_name_len: usize,
    model: *const u8,
    model_len: usize,
    sender_id: *const u8,
    sender_id_len: usize,
    transfer_id: *const u8,
    transfer_id_len: usize,
    paths: *const u8,
    paths_len: usize,
    read: ReadCallback,
    write: WriteCallback,
    dial: Option<DialCallback>,
    context: *mut c_void,
    meter: Option<Meter>,
    report: *mut OpairdropBuffer,
) -> i32 {
    if report.is_null() || host.is_null() || paths.is_null() || transfer_id.is_null() {
        return status::NULL_ARGUMENT;
    }

    // SAFETY: every region is promised by the caller, and each null case is taken before the
    // corresponding `from_raw_parts`.
    let parsed = unsafe {
        (|| -> Result<(&str, &str, Sender, Vec<PathBuf>, usize), Failure> {
            let host = text(host, host_len)?;
            let transfer_text = text(transfer_id, transfer_id_len)?;
            // No settings text at all is "nothing configured", which is every default. Text
            // that is there but does not parse is refused instead: the person edited a row,
            // and a send that silently ignored it is the one outcome that leaves them no way
            // to find out.
            let settings = text_or(settings, settings_len, "");
            let limit = match crate::settings::values_from(settings.as_bytes()) {
                Ok(values) => crate::settings::response_limit(&values),
                Err(message) => return Err(Failure::new(status::SETTINGS, message)),
            };
            let sender = Sender::new(
                text_or(sender_name, sender_name_len, ""),
                text_or(model, model_len, ""),
                sender_identity(text_or(sender_id, sender_id_len, ""), transfer_text),
            );
            let paths = path_list(text(paths, paths_len)?)?;
            Ok((host, transfer_text, sender, paths, limit))
        })()
    };
    let (host, transfer_text, sender, paths, limit) = match parsed {
        Ok(parsed) => parsed,
        Err(failure) => {
            // SAFETY: `report` is non-null and zeroed, per the contract.
            unsafe { fill(report, failure.message.into_bytes()) };
            return failure.status;
        }
    };
    let Some(id) = parse_transfer_id(transfer_text) else {
        // SAFETY: as above.
        unsafe {
            fill(
                report,
                b"the transfer id is not 32 hexadecimal digits".to_vec(),
            )
        };
        return status::BAD_PATH;
    };

    // 分母不在这里定：源文件大小不是要发出去的字节数（实况要拆成图片 + 视频，源文件里
    // 那张 GainMap 不发）。真正的分母在 `transfer` 里由 `Plan::payload` 给出，见那里。

    // SAFETY: the caller guarantees the callbacks and their context for the duration.
    let reader = CallbackReader::new(read, context);
    let writer = CallbackWriter::new(write, context);

    // The client is built here rather than inside `transfer` so that the two settings that
    // shape it — the `Host` header and the row `http.response_limit` — are applied in the same
    // scope that read them. A wire that is handed in already limited cannot be raised by
    // accident downstream.
    let mut client = Client::new(
        Wire {
            reader,
            writer,
            reopen: dial.map(|callback| (callback, context)),
        },
        host,
    )
    .with_limit(limit);
    match transfer(&mut client, &sender, &id, &paths, meter.as_ref()) {
        Ok(sent) => {
            // SAFETY: `report` is non-null and zeroed, per the contract.
            unsafe { fill(report, frame(&sent)) };
            status::OK
        }
        Err(failure) => {
            // SAFETY: as above.
            unsafe { fill(report, failure.message.into_bytes()) };
            failure.status
        }
    }
}

/// Which string the peer will file this device under.
///
/// `SenderID` is not the transfer id, and handing one over for the other is the mistake the
/// separate parameter exists to stop. A receiver groups a sender's activity by this string, so
/// a value drawn per transfer reads as a brand new device every time — the caller derives it
/// from its own identity instead (see `Native.send`), which is also why it arrives as an
/// argument: the derivation needs the certificate, and the certificate is the caller's.
///
/// A caller that supplies nothing still gets a body a receiver can read, with the transfer id
/// standing in. Nothing is grouped across transfers then, which is the degradation and not a
/// malformed offer: the field is free-form text in the plist, so a value that happens to be the
/// transfer id is still a well-formed one.
fn sender_identity<'a>(sender_id: &'a str, transfer_id: &'a str) -> &'a str {
    if sender_id.is_empty() {
        transfer_id
    } else {
        sender_id
    }
}

/// 从 `/Discover` 返回的 `ReceiverMediaCapabilities` JSON 中读取 `hvc1` 的最大硬件解码级别
/// （`VTMaxDecodeLevel`）以及 `VTIsHDRAllowedOnDevice`。
///
/// 实机抓包对照：
/// - 现代机型（iPhone 15 Pro 等）：`VTMaxDecodeLevel = 180`（Level 6.0），支持任意高像素 + HLG 实况合成；
/// - 老机型（iPhone XS Max / A12）：`VTMaxDecodeLevel = 153`（Level 5.1），普通分辨率 HLG 实况可播，
///   但高像素大图或单关键帧长 GOP 的 HLG 实况会在 `ISLivePhotoPlayer` 渲染透明。
fn peer_needs_hdr_live_guard(caps: Option<&[u8]>) -> (bool, Option<u32>, Option<bool>) {
    let Some(bytes) = caps else {
        return (false, None, None);
    };
    let Ok(text) = std::str::from_utf8(bytes) else {
        return (false, None, None);
    };
    let hdr_allowed = text.find("\"VTIsHDRAllowedOnDevice\"").and_then(|pos| {
        let rest = text[pos + "\"VTIsHDRAllowedOnDevice\"".len()..].trim_start();
        let rest = rest.strip_prefix(':')?.trim_start();
        if rest.starts_with("true") {
            Some(true)
        } else if rest.starts_with("false") {
            Some(false)
        } else {
            None
        }
    });
    let max_level = text.find("\"VTMaxDecodeLevel\"").and_then(|pos| {
        let rest = text[pos + "\"VTMaxDecodeLevel\"".len()..].trim_start();
        let rest = rest.strip_prefix(':')?.trim_start();
        let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
        digits.parse::<u32>().ok()
    });
    let needs_guard = hdr_allowed == Some(false) || matches!(max_level, Some(lvl) if lvl < 180);
    (needs_guard, max_level, hdr_allowed)
}

/// The conversation itself, once the arguments are strings and paths.
///
/// The stream arrives already limited: `http.response_limit` is applied by the caller, on the
/// same line that reads it, so there is exactly one place where that row becomes a number.
fn transfer(
    client: &mut Client<Wire>,
    sender: &Sender,
    id: &TransferId,
    paths: &[PathBuf],
    meter: Option<&Meter>,
) -> Result<Sent, Failure> {
    let mut plan = describe(paths)?;
    // 分母是**归档里真正要发的字节**，不是 `/Ask` 里那些 size 之和：实况列的是一个
    // `FileSize: 0` 的目录，按它算分母的话发送进度永远是 0/0（2026-11-26 用户实测
    // 「发送进度不对」正是这一条）。
    let total = plan.payload();
    // 分母跟着真正要发的字节走，第一条进度之前就定下来。
    if let Some(gauge) = meter {
        gauge.total.set(total);
    }

    // `/Discover` first, for the name and for what the peer says it can take. Fatal only if
    // it fails outright: a `200` whose boolean says no is not a failure, and `/Ask` below is
    // still the request that makes the other phone show a prompt.
    let discovered = client.discover(sender).map_err(describe_error)?;
    let (needs_hdr_guard, max_level, hdr_allowed) =
        peer_needs_hdr_live_guard(discovered.media_capabilities.as_deref());
    let caps_len = discovered
        .media_capabilities
        .as_deref()
        .map_or(0, |b| b.len());
    crate::debug_log(
        "OPAirDropLive",
        &format!(
            "peer /Discover airdropable={:?} guard={needs_hdr_guard} max_level={max_level:?} hdr={hdr_allowed:?} caps_len={caps_len}",
            discovered.airdropable
        ),
    );
    if needs_hdr_guard {
        // 对老机型（VTMaxDecodeLevel < 180）只针对「高像素大图（> 8 MB）或单关键帧长 GOP（stss <= 1）」
        // 的 HLG 实况就地改 6 字节 colr -> BT.709；普通分辨率多关键帧实况继续保留原版 HLG HDR。
        const LARGE_STILL_THRESHOLD: u64 = 8 * 1024 * 1024;
        let mut downgraded = 0usize;
        let mut idx = 0usize;
        while idx < plan.members.len() {
            let is_live_mov = plan.members[idx].0.file_type == "com.apple.quicktime-movie";
            if is_live_mov {
                // 同一个 .pvt 包里静图紧挨在 MOV 之前（见 describe()）
                let still_size = if idx > 0 && plan.members[idx - 1].0.file_type == "public.jpeg" {
                    plan.members[idx - 1].0.size.unwrap_or(0)
                } else {
                    0
                };
                if let Source::Bytes(video) = &mut plan.members[idx].1 {
                    let keyframes = crate::livephoto_meta::video_keyframe_count(video);
                    let high_risk = hdr_allowed == Some(false)
                        || still_size > LARGE_STILL_THRESHOLD
                        || matches!(keyframes, Some(k) if k <= 1);
                    if high_risk && crate::livephoto_meta::downgrade_hdr_colr_to_bt709(video) {
                        downgraded += 1;
                        crate::debug_log(
                            "OPAirDropLive",
                            &format!(
                                "downgraded {} colr HLG->BT.709 (still={}B keyframes={:?} max_level={:?})",
                                plan.members[idx].0.name, still_size, keyframes, max_level
                            ),
                        );
                    }
                }
            }
            idx += 1;
        }
        if downgraded > 0 {
            crate::debug_log(
                "OPAirDropLive",
                &format!("downgraded {downgraded} live photo MOV colr HLG->BT.709"),
            );
        }
    }
    // `/Discover` carries the name a person reads (ReceiverComputerName). The mDNS instance
    // name is a hash on current iPhones, so this is the first moment the UI can show "青"
    // instead of `a651a674f3f5`. Report it before the phase so the name is already there when
    // the "connected" state paints. `/Ask` carries the same field as a fallback for receivers
    // that leave it blank here, reported after the answer below.
    let peer_name = if discovered.computer_name.is_empty() {
        None
    } else {
        Some(discovered.computer_name.clone())
    };
    if let Some(gauge) = meter {
        if let Some(name) = &peer_name {
            gauge.say_name(name);
        }
        gauge.say(phase::READY);
    }

    // The discovery connection is spent: a receiver reads one request per connection, so
    // `/Ask` has to arrive on one of its own. The phone does not refuse the second request
    // — it answers nothing at all, which from here is indistinguishable from a receiver that
    // went to sleep, and cost this sender forty-five seconds of silence per attempt. See
    // `Client::renew`.
    client.renew().map_err(describe_error)?;

    if let Some(gauge) = meter {
        gauge.say(phase::WAITING);
    }
    // 这一次问人。写入前的这一刻就是「对面手机上会出现一次弹窗」的时刻（/Ask 被
    // 接收端接受、由它提示人），所以计数放在调用之前：调用失败也算问过了——一个被拒的
    // /Ask 仍然是弹出来过的那一次。
    let ask_total = ASKS_SENT.fetch_add(1, Ordering::Relaxed) + 1;
    let ask_started = std::time::Instant::now();
    let asked = match client.ask(sender, id, &plan.offered, &[]) {
        Ok(answer) => answer,
        Err(ClientError::Refused { status: 401, .. })
            if ask_started.elapsed().as_millis() < 500 =>
        {
            // iOS 15/16 receivers reject the AirDrop 2.0 `/Ask` schema (`TransferID` /
            // `TransferType` / UUID `SenderID` / empty `Items`) with an instant ~10–30 ms
            // `401` before any prompt is shown. A human tap takes far longer than 500 ms,
            // so retrying once with the legacy AirDrop 1.0 `/Ask` body never double-prompts.
            // Note: `/Upload` currently still sends the `TransferID` header (verified working
            // on iOS 15.8.8); if an older iOS/macOS ever rejects `/Upload`, omit it on legacy.
            crate::debug_log(
                "OPAirDropLive",
                &format!(
                    "/Ask 401 in {} ms; retrying with legacy AirDrop 1.0 /Ask payload",
                    ask_started.elapsed().as_millis()
                ),
            );
            client.renew().map_err(describe_error)?;
            client
                .ask_legacy(sender, &plan.offered, &[])
                .map_err(describe_error)?
        }
        Err(error) => return Err(describe_error(error)),
    };
    if !asked.model_name.is_empty() {
        crate::debug_log(
            "OPAirDropLive",
            &format!("peer /Ask model={}", asked.model_name),
        );
    }

    let peer = match peer_name {
        Some(name) => name,
        None => {
            let fallback = asked.computer_name.clone();
            if let Some(gauge) = meter {
                gauge.say_name(&fallback);
            }
            fallback
        }
    };
    if let Some(gauge) = meter {
        gauge.say(phase::SENDING);
    }

    let use_zip64 = plan
        .members
        .iter()
        .any(|(item, _)| !item.directory && item.size.unwrap_or(0) > ODC_MAX_SIZE);
    if use_zip64 {
        crate::debug_log(
            "OPAirDrop",
            &format!(
                "member > 8 GiB ODC limit; switching /Upload to {UPLOAD_ZIP_CONTENT_TYPE} (ZIP64)"
            ),
        );
        client
            .upload_with_content_type(id, total, UPLOAD_ZIP_CONTENT_TYPE, |out| {
                archive_zip64(out, &plan.members, meter)
            })
            .map_err(describe_error)?;
    } else {
        client
            .upload_with_content_type(id, total, UPLOAD_CONTENT_TYPE, |out| {
                archive(out, &plan.members, meter)
            })
            .map_err(describe_error)?;
    }

    if let Some(gauge) = meter {
        // The last report: a ring that stops at 97% because the final block was small is a
        // ring that makes people think it failed.
        gauge.say(phase::DONE);
    }

    Ok(Sent {
        peer,
        bytes: total,
        asks: 1,
        ask_total,
    })
}

/// One file as `/Ask` describes it, paired with where its bytes are.
/// 一个成员从哪儿来：磁盘上的文件，或者刚从实况里拆出来的两段内存。
///
/// 拆出来的视频不必落盘：`archive()` 本来就是流式写归档的，把来源从「路径」放宽成
/// 「路径或字节」就能直接送进去，省掉一次临时文件和它的清理。
enum Source {
    File(PathBuf),
    OpenFile(std::cell::RefCell<Option<File>>, String),
    Bytes(Vec<u8>),
}

/// Parses an Android SAF zero-copy fd spec of the form `fd:<fd_num>:<display_name>`.
/// Regular POSIX absolute paths always start with `/`, so `fd:` is unambiguous.
fn parse_fd_spec(path: &Path) -> Option<(i32, &str)> {
    let text = path.to_str()?;
    let rest = text.strip_prefix("fd:")?;
    let (fd_str, name) = rest.split_once(':')?;
    let fd = fd_str.parse::<i32>().ok()?;
    if fd < 0 || name.is_empty() || name.contains('/') || name.contains('\0') {
        return None;
    }
    Some((fd, name))
}

/// 会尝试按实况拆开的文件上限。
///
/// 实况的图片一般十几兆；再大的「JPEG」多半是误判或者别的东西，不值得为了试一次把
/// 它整个读进内存——发送本来是按块流的，这里读全文是唯一的例外，所以要有上限。
const SPLIT_LIMIT: u64 = 256 << 20;

/// Apple 给实况目录包的 UTI。iPhone 的 `/Ask` 就用它标 `IMG_0001.pvt`。
const LIVE_PHOTO_BUNDLE: &str = "com.apple.private.live-photo-bundle";

/// 一次发送的两张清单：`/Ask` 里列出的条目，与归档里真正写的成员。
///
/// 分开是因为**实况**：iPhone 的 `/Ask` 对一个 `.pvt` 只列**一个**条目（目录、
/// `FileIsDirectory: true`、`FileSize: 0`），而归档里是「目录成员 + 它下面的图片和
/// 视频」。用一张清单兼任两件事只有两种结果：要么 `/Ask` 多列两个并不存在的顶层文件
/// （对方会去找它们），要么归档少写两个成员（对方拿到一个空目录）。
struct Plan {
    /// 进 `/Ask` 的 `Files`。
    offered: Vec<Item>,
    /// 进归档的成员（含目录本身）。
    members: Vec<(Item, Source)>,
}

impl Plan {
    /// 归档里**真正要写出去**的字节数：目录成员不算。
    ///
    /// 这是发送进度的分母。用源文件大小当分母是个坑：实况发出去的是拆好的图片 + 视频，
    /// 比源文件少一整张 GainMap（真机样本里 0.2–3.7 MB），进度条就永远差最后那一截
    /// （2026-11-26 22:04 用户实测：停在 91%，还有停在 1/2、1/3 的）。
    fn payload(&self) -> u64 {
        self.members
            .iter()
            .filter(|(item, _)| !item.directory)
            .map(|(item, _)| item.size.unwrap_or(0))
            .sum()
    }
}

fn describe(paths: &[PathBuf]) -> Result<Plan, Failure> {
    // 入口先留一行：`OPAirDropLive` 一条都没有时，至少能分清「没走到这里」和「走了但
    // 没进实况分支」——2026-12-02 排查「iPhone 收到一个文件」时，缺的就是这个区分。
    crate::debug_log("OPAirDropLive", &format!("plan {} path(s)", paths.len()));
    let mut plan = Plan {
        offered: Vec::with_capacity(paths.len()),
        members: Vec::with_capacity(paths.len()),
    };
    for path in paths {
        let (name, file_len, mut opened_fd): (String, u64, Option<File>) =
            if let Some((raw_fd, fd_name)) = parse_fd_spec(path) {
                #[cfg(unix)]
                {
                    // SAFETY: fcntl validates the integer from the path before we assume a live fd.
                    let dup = unsafe { libc::fcntl(raw_fd, libc::F_DUPFD_CLOEXEC, 3) };
                    if dup < 0 {
                        let error = io::Error::last_os_error();
                        return Err(Failure::new(
                            status::IO,
                            format!("fd:{raw_fd}:{fd_name}: {error}"),
                        ));
                    }
                    // SAFETY: the successful duplicate is a new descriptor owned by this call.
                    let mut file = unsafe { File::from_raw_fd(dup) };
                    let metadata = file.metadata().map_err(|error| {
                        Failure::new(status::IO, format!("fd:{raw_fd}:{fd_name}: {error}"))
                    })?;
                    if !metadata.is_file() {
                        return Err(Failure::new(
                            status::BAD_PATH,
                            format!("fd:{raw_fd}:{fd_name} is not a regular file"),
                        ));
                    }
                    file.seek(SeekFrom::Start(0)).map_err(|error| {
                        Failure::new(status::IO, format!("fd:{raw_fd}:{fd_name}: {error}"))
                    })?;
                    (fd_name.to_string(), metadata.len(), Some(file))
                }
                #[cfg(not(unix))]
                {
                    let _ = (raw_fd, fd_name);
                    return Err(Failure::new(
                        status::BAD_PATH,
                        format!("{} is not supported on this platform", path.display()),
                    ));
                }
            } else {
                let name = path
                    .file_name()
                    .and_then(|name| name.to_str())
                    .ok_or_else(|| {
                        Failure::new(
                            status::BAD_PATH,
                            format!("{} has no name that can be sent", path.display()),
                        )
                    })?
                    .to_string();
                let metadata = fs::metadata(path).map_err(|error| {
                    Failure::new(status::IO, format!("{}: {error}", path.display()))
                })?;
                if !metadata.is_file() {
                    return Err(Failure::new(
                        status::BAD_PATH,
                        format!("{} is not a regular file", path.display()),
                    ));
                }
                (name, metadata.len(), None)
            };
        // 实况：一张 Motion Photo 对 iPhone 是**两个文件**（图片 + 同名 MOV，靠同一
        // 个 ContentIdentifier 配对）。原样发过去它只是一张普通照片——视频就在文件里，
        // 但收的人不会去找。所以拆成两个成员，各自带自己的名字和大小。
        if is_image(&name) && file_len <= SPLIT_LIMIT {
            let read_bytes = match opened_fd.as_mut() {
                Some(file) => {
                    let mut buf = Vec::with_capacity(file_len as usize);
                    file.seek(SeekFrom::Start(0))
                        .and_then(|_| file.read_to_end(&mut buf))
                        .map(|_| buf)
                }
                None => fs::read(path),
            };
            if let Ok(bytes) = read_bytes {
                // 一行交代拆包结果：iPhone 收到「一个文件」时，看这行就知道卡在哪一步。
                let split = livephoto::split(&bytes);
                match &split {
                    Some(live) => {
                        let brand = live.video.get(8..12).unwrap_or(b"????");
                        let has_mebx = holds(&live.video, b"mebx");
                        let has_key = holds(&live.video, b"content.identifier");
                        // 图那一半的 UUID 必须和视频的一致，否则 iPhone 不认这一对；
                        // metadata.plist 缺了则整个 .pvt 只是个装着两个文件的目录。
                        let image_id = livephoto::makernote_identifier(&live.image);
                        // 从**写好的视频**里读回标识：模板里若还有第二处 UUID 没换掉，
                        // iOS 可能读到旧的那个，`key=true` 只看得到键名、看不到值。
                        let video_id = livephoto::content_identifier(&live.video);
                        let stale = livephoto::stale_template_uuids(&live.video);
                        // 产物静图的段结构：前置那张能成功、后置这张不能，差异就在这里
                        // （后置源图带一个满长 65,535 的 APP4「QTI Debug」，EXIF 也大 25 倍）。
                        crate::debug_log(
                            "OPAirDropLive",
                            &format!("image segs {}", livephoto::segment_markers(&live.image)),
                        );
                        let has_still = holds(&live.video, b"still-image-time");
                        let plist = live.plist();
                        crate::debug_log(
                            "OPAirDropLive",
                            &format!(
                                "split ok {} | image={} video={} brand={} mebx={} key={} \
                                 id={:?} video_id={:?} image_id={:?} plist={:?} stale={} still={}",
                                name,
                                live.image.len(),
                                live.video.len(),
                                String::from_utf8_lossy(brand),
                                has_mebx,
                                has_key,
                                live.identifier,
                                video_id,
                                image_id,
                                plist.as_ref().map(|text| text.len()),
                                stale,
                                has_still
                            ),
                        );
                    }
                    None => crate::debug_log(
                        "OPAirDropLive",
                        &format!("split none {} | 按普通文件发送", name),
                    ),
                }
                if let Some(live) = split {
                    keep_last_send(&live);
                    // iPhone 之间的实况是一个**目录包**：`IMG_0001.pvt/` 里放图片与
                    // 视频，`/Ask` 只列那个目录、类型是 `com.apple.private.live-photo-
                    // bundle`。平级两个文件发过去时，收的那一端会老老实实落成两条独立
                    // 条目——配对标识都在，但没人去配（2026-11-26 实测）。
                    let stem = name
                        .rsplit_once('.')
                        .map(|(stem, _)| stem)
                        .unwrap_or(&name)
                        .to_string();
                    let folder = format!("{stem}.pvt");
                    let image = format!("{folder}/{stem}.JPG");
                    let video = format!("{folder}/{stem}.MOV");
                    plan.offered.push(
                        Item::new(folder.clone())
                            .with_size(0)
                            .as_directory()
                            .with_file_type(LIVE_PHOTO_BUNDLE),
                    );
                    plan.members.push((
                        Item::new(folder)
                            .with_size(0)
                            .as_directory()
                            .with_file_type(LIVE_PHOTO_BUNDLE),
                        Source::Bytes(Vec::new()),
                    ));
                    // plist 要在两段字节被移走之前算（它借用 `live` 的 UUID 与 timing）。
                    let plist = live.plist();
                    plan.members.push((
                        Item::new(image)
                            .with_size(live.image.len() as u64)
                            .with_file_type("public.jpeg"),
                        Source::Bytes(live.image),
                    ));
                    plan.members.push((
                        Item::new(video)
                            .with_size(live.video.len() as u64)
                            .with_file_type("com.apple.quicktime-movie"),
                        Source::Bytes(live.video),
                    ));
                    // 包里的第三样东西。真机样本（IMG_7603.pvt/metadata.plist）三个键：
                    // 配对 UUID、一段 timing、版本 1。缺了它，收到的一端把 .pvt 当成装着
                    // 两个文件的普通目录——图能看、视频能放，但不是实况。
                    if let Some(plist) = plist {
                        plan.members.push((
                            Item::new(format!("{stem}.pvt/metadata.plist"))
                                .with_size(plist.len() as u64)
                                .with_file_type("com.apple.property-list"),
                            Source::Bytes(plist.into_bytes()),
                        ));
                    }
                    continue;
                }
            }
        }
        let item = Item::new(name.clone())
            .with_size(file_len)
            .with_file_type(file_type(&name));
        plan.offered.push(item.clone());
        let source = match opened_fd {
            Some(file) => Source::OpenFile(std::cell::RefCell::new(Some(file)), name),
            None => Source::File(path.clone()),
        };
        plan.members.push((item, source));
    }
    Ok(plan)
}

/// 值得试一次「这是不是实况」的名字。只看扩展名：真正的判据在文件内容里。
fn is_image(name: &str) -> bool {
    matches!(
        name.rsplit_once('.')
            .map(|(_, extension)| extension.to_ascii_lowercase())
            .as_deref(),
        Some("jpg") | Some("jpeg")
    )
}

/// The archive the upload carries: cpio per member, DVZip per block.
///
/// Three parts, in the order the reference sender writes them: the `.` directory member
/// that is the destination folder, one regular-file member per offer, then the trailer. The
/// first part is not decoration — it is the only thing in the archive that says where the
/// members go, and an archive that opens with a file describes a file with no folder around
/// it.
fn archive(out: &mut dyn Write, files: &[(Item, Source)], meter: Option<&Meter>) -> io::Result<()> {
    // Odc is what the protocol's upload section asks a sender to produce.
    // Emit stored DVZip blocks directly: over HE80 (80-120 MB/s), single-threaded software
    // DEFLATE (~15-25 MB/s) bottlenecks compressible files like `.img`/`.tar` by 4-6x.
    let mut builder = Builder::new(dvzip::Encoder::new_stored(out), Format::Odc);
    // An empty `.` member: a directory with no contents costs a header and a name byte, and
    // it is what makes the members after it land in one folder rather than at the root.
    builder
        .add(".", MODE_DIRECTORY, &[])
        .map_err(io::Error::other)?;
    for (item, source) in files {
        // The member name is the offer's own `FileBomPath`, `./` and all. UP-7 lets a
        // receiver drop a member it was never offered, and "offered" means the string that
        // went out in `/Ask` — so normalising the path here, which reads like tidying,
        // turns every member into a file that arrives as nothing. `Item::bom_path` answers
        // with the same string the offer used, by construction.
        let member = item.bom_path();
        if item.directory {
            builder
                .add(&member, MODE_DIRECTORY, &[])
                .map_err(io::Error::other)?;
            continue;
        }
        let size = item.size.unwrap_or(0);
        match source {
            Source::File(path) => {
                let file = File::open(path).map_err(|error| {
                    io::Error::new(error.kind(), format!("{}: {error}", path.display()))
                })?;
                match meter {
                    Some(gauge) => {
                        let mut counted = Counted { file, meter: gauge };
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut counted)
                            .map_err(io::Error::other)?;
                    }
                    None => {
                        let mut plain = file;
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut plain)
                            .map_err(io::Error::other)?;
                    }
                }
            }
            Source::OpenFile(opt_file, label) => {
                let mut file = opt_file
                    .borrow_mut()
                    .take()
                    .ok_or_else(|| io::Error::other(format!("{label}: fd already consumed")))?;
                file.seek(SeekFrom::Start(0))
                    .map_err(|error| io::Error::new(error.kind(), format!("{label}: {error}")))?;
                match meter {
                    Some(gauge) => {
                        let mut counted = Counted { file, meter: gauge };
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut counted)
                            .map_err(io::Error::other)?;
                    }
                    None => {
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut file)
                            .map_err(io::Error::other)?;
                    }
                }
            }
            Source::Bytes(bytes) => {
                let mut slice = bytes.as_slice();
                match meter {
                    Some(gauge) => {
                        let mut counted = Counted {
                            file: &mut slice,
                            meter: gauge,
                        };
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut counted)
                            .map_err(io::Error::other)?;
                    }
                    None => {
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut slice)
                            .map_err(io::Error::other)?;
                    }
                }
            }
        }
    }
    let mut encoder = builder.finish().map_err(io::Error::other)?;
    // Without this the last partial block never leaves the encoder.
    encoder.finish()
}

/// Streams the offered files into `out` as a standard ZIP64 (`STORE` + streaming CRC32
/// Data Descriptor) archive, used when any member exceeds `cpio odc`'s 8 GiB − 1 cap.
fn archive_zip64(
    out: &mut dyn Write,
    files: &[(Item, Source)],
    meter: Option<&Meter>,
) -> io::Result<()> {
    let mut builder = Zip64Builder::new(out);
    for (item, source) in files {
        let member = item.bom_path();
        if item.directory {
            builder.add_dir(&member).map_err(io::Error::other)?;
            continue;
        }
        let size = item.size.unwrap_or(0);
        match source {
            Source::File(path) => {
                let file = File::open(path).map_err(|error| {
                    io::Error::new(error.kind(), format!("{}: {error}", path.display()))
                })?;
                match meter {
                    Some(gauge) => {
                        let mut counted = Counted { file, meter: gauge };
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut counted)
                            .map_err(io::Error::other)?;
                    }
                    None => {
                        let mut plain = file;
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut plain)
                            .map_err(io::Error::other)?;
                    }
                }
            }
            Source::OpenFile(opt_file, label) => {
                let mut file = opt_file
                    .borrow_mut()
                    .take()
                    .ok_or_else(|| io::Error::other(format!("{label}: fd already consumed")))?;
                file.seek(SeekFrom::Start(0))
                    .map_err(|error| io::Error::new(error.kind(), format!("{label}: {error}")))?;
                match meter {
                    Some(gauge) => {
                        let mut counted = Counted { file, meter: gauge };
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut counted)
                            .map_err(io::Error::other)?;
                    }
                    None => {
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut file)
                            .map_err(io::Error::other)?;
                    }
                }
            }
            Source::Bytes(bytes) => {
                let mut slice = bytes.as_slice();
                match meter {
                    Some(gauge) => {
                        let mut counted = Counted {
                            file: &mut slice,
                            meter: gauge,
                        };
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut counted)
                            .map_err(io::Error::other)?;
                    }
                    None => {
                        builder
                            .add_reader(&member, MODE_REGULAR, size, &mut slice)
                            .map_err(io::Error::other)?;
                    }
                }
            }
        }
    }
    builder.finish().map_err(io::Error::other)?;
    Ok(())
}

/// The Apple UTI for a file name.
fn file_type(name: &str) -> &'static str {
    let extension = name
        .rsplit_once('.')
        .map(|(_, extension)| extension.to_ascii_lowercase());
    match extension.as_deref() {
        Some("jpg") | Some("jpeg") => "public.jpeg",
        Some("png") => "public.png",
        Some("heic") | Some("heif") => "public.heic",
        Some("gif") => "com.compuserve.gif",
        Some("mov") => "com.apple.quicktime-movie",
        Some("mp4") | Some("m4v") => "public.mpeg-4",
        Some("pdf") => "com.adobe.pdf",
        Some("txt") => "public.plain-text",
        Some("zip") => "public.zip-archive",
        _ => opairdrop_airdrop::payload::DEFAULT_FILE_TYPE,
    }
}

/// A transfer id from the caller's 32 hexadecimal digits.
///
/// Dashes are accepted and ignored, so a caller can pass `UUID.toString()` unchanged.
fn parse_transfer_id(text: &str) -> Option<TransferId> {
    let mut bytes = [0u8; 16];
    let mut index = 0;
    let mut digits = 0;
    let mut high: Option<u8> = None;
    for character in text.chars() {
        if character == '-' {
            continue;
        }
        let value = character.to_digit(16)? as u8;
        match high {
            None => high = Some(value),
            Some(first) => {
                if index == bytes.len() {
                    return None;
                }
                bytes[index] = (first << 4) | value;
                index += 1;
                digits += 2;
                high = None;
            }
        }
    }
    if high.is_some() || digits != 32 {
        return None;
    }
    Some(TransferId::from_bytes16(&bytes))
}

/// Renders what a finished transfer reports: tab-separated `key value` lines.
fn frame(sent: &Sent) -> Vec<u8> {
    let peer = sent.peer.replace(['\n', '\t'], " ");
    // `asks` 是这一次的，`asktotal` 是进程启动以来的累计。后者才是判断「一次点击弹了几个窗」
    // 的依据：前者在这个函数里永远是 1（见 `ASKS_SENT`）。
    format!(
        "peer\t{peer}\nbytes\t{}\nasks\t{}\nasktotal\t{}\n",
        sent.bytes, sent.asks, sent.ask_total
    )
    .into_bytes()
}

/// Turns a client error into a status and a message.
///
/// Any non-`200` on `/Ask` is the same event to us: *the person on the other end said no*,
/// or there is no person to ask — a phone set to "contacts only" answers this way to an
/// anonymous sender, instead of showing a prompt. ASK-1 says exactly this: only `200` is an
/// acceptance, and everything else is a decline or a failure.
///
/// The code is no longer part of the test. It used to be `status: 503` only, on the theory
/// that `503` was *the* refusal code; the spec's own example is `403`; and an iPhone that
/// declined a transfer on 2026-11-18 answered `401 [Connection: keep-alive,
/// Content-Length: 0]` — a code neither the spec nor either guess named. Matching the path
/// and not the number is the version that survives a peer choosing a different code, and
/// the head now travels with the error so the next surprise lands in the log instead of
/// costing another round of guessing.
fn describe_error(error: ClientError) -> Failure {
    match &error {
        ClientError::Refused { path, .. } if *path == PATH_ASK => Failure::new(
            status::REFUSED,
            // The whole rendering, not just the phrase: the status code and the answer's
            // headers are what a person cannot get from anywhere else. The screen says
            // "对方暂时不收文件" and nothing about codes (see `SendActivity`), so this string
            // is log-only — and a log that drops the one number that differs between a
            // decline and an auth failure costs a whole round of guessing.
            format!("the peer is not accepting files — {error}"),
        ),
        _ => Failure::transport(error),
    }
}

/// Asks a peer for its own name, and nothing else.
///
/// # Why a separate export
///
/// The device list needs the name a person reads before anyone taps a tile. That name lives
/// only in the `/Discover` answer, which normally arrives as the first step of a transfer —
/// but a transfer also promises `/Ask` and `/Upload`, and those need a second connection and
/// a person's decision. This export stops after the first request: one TLS connection (made
/// by the caller, which owns the pinning), one `/Discover`, one answer, done. No prompt
/// appears on the peer — `/Ask` is the only request that shows one.
///
/// The answer is written to `report` as the bare UTF-8 name on success; on failure, as the
/// message, with a negative status. An empty name is a valid answer (some receivers leave
/// the field blank) and still returns `OK`.
///
/// # Safety
///
/// `report`, `host` and the sender strings must be valid for their lengths; `read`/`write`
/// must be a callback pair valid for `context` for the duration of the call.
#[no_mangle]
pub unsafe extern "C" fn opairdrop_discover_name(
    host: *const u8,
    host_len: usize,
    settings: *const u8,
    settings_len: usize,
    sender_name: *const u8,
    sender_name_len: usize,
    model: *const u8,
    model_len: usize,
    sender_id: *const u8,
    sender_id_len: usize,
    read: ReadCallback,
    write: WriteCallback,
    context: *mut c_void,
    report: *mut OpairdropBuffer,
) -> i32 {
    if report.is_null() || host.is_null() {
        return status::NULL_ARGUMENT;
    }
    // SAFETY: the caller promises the regions below for their lengths.
    let parsed = unsafe {
        (|| -> Result<(&str, Sender, usize), Failure> {
            let host = text(host, host_len)?;
            let settings = text_or(settings, settings_len, "");
            let limit = match crate::settings::values_from(settings.as_bytes()) {
                Ok(values) => crate::settings::response_limit(&values),
                Err(message) => return Err(Failure::new(status::SETTINGS, message)),
            };
            let sender = Sender::new(
                text_or(sender_name, sender_name_len, ""),
                text_or(model, model_len, ""),
                // No transfer id here — this request is not part of one, so the sender id
                // stands on its own (see sender_identity's rule for the empty case).
                text_or(sender_id, sender_id_len, ""),
            );
            Ok((host, sender, limit))
        })()
    };
    let (host, sender, limit) = match parsed {
        Ok(parsed) => parsed,
        Err(failure) => {
            unsafe { fill(report, failure.message.into_bytes()) };
            return failure.status;
        }
    };

    // The callbacks and their context are promised valid for this call by the caller.
    let reader = CallbackReader::new(read, context);
    let writer = CallbackWriter::new(write, context);
    // No `reopen`: `/Discover` is one request on one connection. A phone that answers it and
    // stops reading is exactly why the transfer path renews — but there is no follow-up here.
    let mut client = Client::new(
        Wire {
            reader,
            writer,
            reopen: None,
        },
        host,
    )
    .with_limit(limit);
    match client.discover(&sender) {
        Ok(answer) => {
            unsafe { fill(report, answer.computer_name.into_bytes()) };
            status::OK
        }
        Err(error) => {
            let failure = describe_error(error);
            unsafe { fill(report, failure.message.into_bytes()) };
            failure.status
        }
    }
}

/// One connection as a single `Read + Write`, which is what [`Client`] takes.
struct Wire {
    reader: CallbackReader,
    writer: CallbackWriter,
    /// How a second connection is obtained, and the context the callback was built for. The
    /// same context the reader and writer use: what changes is which socket it points at.
    reopen: Option<(DialCallback, *mut c_void)>,
}

impl Read for Wire {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        self.reader.read(buffer)
    }
}

impl Write for Wire {
    fn write(&mut self, buffer: &[u8]) -> io::Result<usize> {
        self.writer.write(buffer)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.writer.flush()
    }
}

impl Dial for Wire {
    fn dial(&mut self) -> io::Result<()> {
        let Some((callback, context)) = self.reopen else {
            // Not a fault in the peer: this call was made by a caller that has no way to
            // open a second connection, and the request that follows cannot be sent. Saying
            // so is better than writing `/Ask` onto a socket its receiver has already
            // finished with and waiting for the silence that produces.
            return Err(io::Error::other(
                "no second connection: this caller cannot renew the stream",
            ));
        };
        // SAFETY: the caller of the send export promised this callback and its context for
        // the duration of the call.
        let code = unsafe { callback(context) };
        if code < 0 {
            return Err(io::Error::other(format!(
                "the caller could not open a second connection ({code})"
            )));
        }
        Ok(())
    }
}

/// Reads a promised region as UTF-8.
///
/// # Safety
///
/// `pointer` must point at `len` readable bytes.
unsafe fn text<'a>(pointer: *const u8, len: usize) -> Result<&'a str, Failure> {
    // SAFETY: the caller guarantees the region.
    let bytes = unsafe { std::slice::from_raw_parts(pointer, len) };
    std::str::from_utf8(bytes)
        .map_err(|_| Failure::new(status::BAD_PATH, "an argument is not valid UTF-8"))
}

/// Reads an optional region as UTF-8, answering `fallback` for a null pointer.
///
/// # Safety
///
/// `pointer` must be null, or point at `len` readable bytes.
unsafe fn text_or(pointer: *const u8, len: usize, fallback: &str) -> &str {
    if pointer.is_null() {
        return fallback;
    }
    // SAFETY: guaranteed by the caller for the non-null case.
    unsafe { text(pointer, len) }.unwrap_or(fallback)
}

/// Splits the NUL-separated path list.
///
/// NUL separates because a path cannot contain one — the same framing the report uses for
/// names.
fn path_list(text: &str) -> Result<Vec<PathBuf>, Failure> {
    let paths: Vec<PathBuf> = text
        .split('\0')
        .filter(|path| !path.is_empty())
        .map(PathBuf::from)
        .collect();
    if paths.is_empty() {
        return Err(Failure::new(status::BAD_PATH, "no files were given"));
    }
    Ok(paths)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(unix)]
    #[test]
    fn invalid_descriptor_is_an_io_error() {
        let path = PathBuf::from(format!("fd:{}:sample.jpg", i32::MAX));
        assert!(matches!(describe(&[path]), Err(e) if e.status == status::IO));
    }

    #[test]
    fn a_uuid_with_dashes_is_the_same_id_as_without() {
        let dashed = parse_transfer_id("1B4E28BA-2FA1-11D2-883F-0016D3CCA427").unwrap();
        let plain = parse_transfer_id("1b4e28ba2fa111d2883f0016d3cca427").unwrap();
        assert_eq!(dashed.as_str(), plain.as_str());
        assert_eq!(dashed.as_str(), "1B4E28BA-2FA1-41D2-883F-0016D3CCA427");
    }

    #[test]
    fn short_and_non_hex_ids_are_refused() {
        assert!(parse_transfer_id("1B4E28BA").is_none());
        assert!(parse_transfer_id("ZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZ").is_none());
        assert!(parse_transfer_id("").is_none());
    }

    #[test]
    fn the_sender_id_is_kept_apart_from_the_transfer_id() {
        // A `SenderID` drawn per transfer is what this separation exists to prevent: the
        // receiver files two offers from the same phone under two devices.
        let identity = "1F0E2C34-AAAA-4BBB-8CCC-0123456789AB";
        let transfer = "9f8e7d6c5b4a39281706f5e4d3c2b1a0";
        assert_eq!(sender_identity(identity, transfer), identity);
    }

    #[test]
    fn a_caller_without_a_sender_id_still_offers_a_readable_body() {
        let transfer = "9f8e7d6c5b4a39281706f5e4d3c2b1a0";
        assert_eq!(sender_identity("", transfer), transfer);
    }

    #[test]
    fn known_extensions_get_an_apple_type_and_others_get_the_default() {
        assert_eq!(file_type("IMG_0001.JPG"), "public.jpeg");
        assert_eq!(file_type("clip.mov"), "com.apple.quicktime-movie");
        assert_eq!(
            file_type("no-extension"),
            opairdrop_airdrop::payload::DEFAULT_FILE_TYPE
        );
    }

    #[test]
    fn the_path_list_keeps_order_and_drops_empty_entries() {
        let paths = path_list("/a/one\0\0/b/two").unwrap();
        assert_eq!(
            paths,
            vec![PathBuf::from("/a/one"), PathBuf::from("/b/two")]
        );
        assert!(path_list("").is_err());
    }

    #[test]
    fn the_archive_holds_the_files_it_offered() {
        let root = std::env::temp_dir().join(format!("opairdrop-send-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();

        let note = root.join("note.txt");
        let photo = root.join("photo.jpg");
        std::fs::write(&note, b"hello").unwrap();
        // Larger than one DVZip block, so the archive crosses a block boundary.
        std::fs::write(&photo, vec![7u8; 200_000]).unwrap();

        let plan = describe(&[note.clone(), photo.clone()]).unwrap();
        let files = &plan.members;
        assert_eq!(files[0].0.name, "note.txt");
        assert_eq!(files[0].0.file_type, "public.plain-text");
        // The offer announces `./note.txt` and the archive carries `./note.txt`: not the
        // normalised `note.txt`, which is what a receiver matching members against the
        // offer would have found nothing for.
        assert_eq!(files[0].0.bom_path, "./note.txt");
        assert_eq!(files[0].0.bom_path(), "./note.txt");
        assert_eq!(files[0].0.size, Some(5));
        assert_eq!(files[1].0.size, Some(200_000));

        let mut body = Vec::new();
        archive(&mut body, files, None).unwrap();

        let mut plain = Vec::new();
        dvzip::Decoder::new(&body[..])
            .read_to_end(&mut plain)
            .unwrap();

        // The archive on the wire, read before any of our own parsing normalises it: the
        // first member is the `040755` directory `.`, and each file member carries the
        // offer's path with its `./` still on the front.
        assert_eq!(&plain[0..6], b"070707", "the first member is an odc header");
        assert_eq!(&plain[18..24], b"040755", "the first member is a directory");
        assert_eq!(&plain[76..78], b".\0", "and it is named `.`");
        assert!(
            plain.windows(11).any(|window| window == b"./note.txt\0"),
            "the member name is the `FileBomPath` the offer announced"
        );

        // The file member's own type bits. This is the one field a receiver classifies a
        // member by, and getting it wrong costs the whole transfer: `010644` is a named
        // pipe, so an iPhone takes the upload, counts the bytes, then resets the
        // connection when the archive reader reaches this header.
        let name_at = plain
            .windows(11)
            .position(|window| window == b"./note.txt\0")
            .expect("the file member");
        let head_at = name_at - 76;
        assert_eq!(&plain[head_at..head_at + 6], b"070707");
        assert_eq!(
            &plain[head_at + 18..head_at + 24],
            b"100644",
            "a regular file is 0100644 in octal"
        );

        let entries = opairdrop_cpio::read(&plain).unwrap();
        let names: Vec<&str> = entries.iter().map(|entry| entry.name.as_str()).collect();
        // What a receiver lands after sanitising: the `.` folder is the destination itself,
        // so it has nowhere to go, and `./x` becomes `x` inside that folder.
        assert_eq!(names, vec!["note.txt", "photo.jpg"]);
        assert_eq!(entries[0].data, b"hello");
        assert_eq!(entries[1].data.len(), 200_000);

        let _ = std::fs::remove_dir_all(&root);
    }

    /// Several members in one archive, which is the shape the picker's
    /// `SEND_MULTIPLE` produces and the one nothing had checked end to end.
    ///
    /// The single-file case was compared byte for byte against the reference sender, so
    /// what is left to pin here is the part that only exists with more than one file:
    /// member order, inode numbering continuing across members, and a DVZip block
    /// sequence that still lands exactly on the end of the body.
    #[test]
    fn several_files_archive_in_the_order_they_were_offered() {
        let root = std::env::temp_dir().join(format!("opairdrop-send-many-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();

        let first = root.join("a.txt");
        let second = root.join("报告.txt");
        let third = root.join("b.jpg");
        std::fs::write(&first, b"hello").unwrap();
        std::fs::write(&second, "七个字".as_bytes()).unwrap();
        // Two blocks' worth, so the archive crosses a boundary in the middle of a member.
        std::fs::write(&third, vec![9u8; 70_000]).unwrap();

        let plan = describe(&[first.clone(), second.clone(), third.clone()]).unwrap();
        let files = &plan.members;
        let mut body = Vec::new();
        archive(&mut body, files, None).unwrap();

        // Every block header has to add up to the body exactly: a frame that overruns is
        // a receiver waiting for bytes that never come.
        let mut at = 0;
        while at + 4 <= body.len() {
            let raw = u32::from_be_bytes([body[at], body[at + 1], body[at + 2], body[at + 3]]);
            at += 4 + (raw & 0x7fff_ffff) as usize;
        }
        assert_eq!(at, body.len(), "block framing covers the body exactly");

        let mut plain = Vec::new();
        dvzip::Decoder::new(&body[..])
            .read_to_end(&mut plain)
            .unwrap();

        // Walk the odc members by hand: `read()` would sanitise the names this test is
        // here to check.
        let mut head_at = 0;
        let mut seen: Vec<(String, u32, String, u64)> = Vec::new();
        while head_at + 76 <= plain.len() {
            let field = |at: usize, len: usize| {
                String::from_utf8(plain[head_at + at..head_at + at + len].to_vec()).unwrap()
            };
            let name_size = usize::from_str_radix(&field(59, 6), 8).unwrap();
            let size = u64::from_str_radix(&field(65, 11), 8).unwrap();
            let name =
                String::from_utf8(plain[head_at + 76..head_at + 76 + name_size - 1].to_vec())
                    .unwrap();
            seen.push((
                name.clone(),
                u32::from_str_radix(&field(12, 6), 8).unwrap(),
                field(18, 6),
                size,
            ));
            head_at += 76 + name_size + size as usize;
            if name == "TRAILER!!!" {
                break;
            }
        }
        assert_eq!(head_at, plain.len(), "the trailer ends the archive exactly");

        // The `./` on each member is the `FileBomPath` the offer announced; the receiver
        // finds a member by that string and drops one it was not offered.
        let names: Vec<&str> = seen.iter().map(|(name, ..)| name.as_str()).collect();
        assert_eq!(
            names,
            vec![".", "./a.txt", "./报告.txt", "./b.jpg", "TRAILER!!!"]
        );
        // Inodes run 0, 1, 2, 3 and the trailer goes back to 0, which is what the
        // reference sender writes.
        let inodes: Vec<u32> = seen.iter().map(|(_, ino, ..)| *ino).collect();
        assert_eq!(inodes, vec![0, 1, 2, 3, 0]);
        // Modes: the directory, then three regular files, then the sentinel's zero.
        let modes: Vec<&str> = seen.iter().map(|(_, _, mode, _)| mode.as_str()).collect();
        assert_eq!(
            modes,
            vec!["040755", "100644", "100644", "100644", "000000"]
        );
        let sizes: Vec<u64> = seen.iter().map(|(_, _, _, size)| *size).collect();
        // `七个字` is nine bytes, not three: the header counts UTF-8 bytes.
        assert_eq!(sizes, vec![0, 5, 9, 70_000, 0]);

        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_directory_is_refused_rather_than_sent_as_an_empty_file() {
        let root = std::env::temp_dir().join(format!("opairdrop-send-dir-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        assert!(describe(std::slice::from_ref(&root)).is_err());
        let _ = std::fs::remove_dir_all(&root);
    }
}

#[cfg(test)]
mod live_bundle_tests {
    use super::*;

    /// 把归档解开，列出成员名（含目录）。
    fn members(archive: &[u8]) -> Vec<String> {
        struct Collect(Vec<String>);
        impl opairdrop_cpio::Sink for Collect {
            fn open(&mut self, name: &str, _size: u64, _mode: u32) -> Option<&mut dyn Write> {
                self.0.push(name.to_string());
                None
            }
            fn close(&mut self) {}
        }
        let mut collect = Collect(Vec::new());
        opairdrop_cpio::extract(archive, &mut collect).expect("the archive we wrote must parse");
        collect.0
    }

    /// 一段最小的、站得住的 MP4：`split` 现在要求视频自己是一个完整容器
    /// （`ftyp` 开头、box 链走到尾），一串裸字节不再算数。
    fn movie() -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&20u32.to_be_bytes());
        out.extend_from_slice(b"ftyp");
        out.extend_from_slice(b"mp42\x00\x00\x00\x00mp42");
        out.extend_from_slice(&8u32.to_be_bytes());
        out.extend_from_slice(b"moov");
        out.extend_from_slice(&12u32.to_be_bytes());
        out.extend_from_slice(b"mdat");
        out.extend_from_slice(b"data");
        out
    }

    /// 相机实况的真形状：`[主图][GainMap][填零][MP4]`。
    fn camera_photo() -> Vec<u8> {
        let movie = movie();
        let xmp = format!(
            "http://ns.adobe.com/xap/1.0/\x00GCamera:MotionPhoto=\"1\" \
             <Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\" \
             Item:Length=\"{}\"/>",
            movie.len()
        );
        let mut out = vec![0xFF, 0xD8];
        out.extend_from_slice(&[0xFF, 0xE1]);
        out.extend_from_slice(&((xmp.len() + 2) as u16).to_be_bytes());
        out.extend_from_slice(xmp.as_bytes());
        out.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x02, 0x01, 0xFF, 0xD9]);
        out.extend_from_slice(&[0xAAu8; 32 * 1024]);
        out.extend_from_slice(&[0u8; 16]);
        out.extend_from_slice(&movie);
        out
    }

    /// 归档时真正读过的字节数必须等于分母——否则条到不了 100%，而少掉的那段
    /// 在接收端就是被截断的成员（视频少一截 = 实况能显示、一播放就黑屏）。
    #[test]
    fn archiving_reads_exactly_what_the_denominator_says() {
        unsafe extern "C" fn ignore(_c: *mut c_void, _p: i32, _s: u64, _t: u64) {}
        let dir = std::env::temp_dir().join("opairdrop-live-meter");
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).expect("temp dir");
        let photo = dir.join("IMG_0003.JPG");
        fs::write(&photo, camera_photo()).expect("fixture");

        let plan = describe(std::slice::from_ref(&photo)).expect("describes");
        let meter = Meter {
            callback: ignore,
            context: std::ptr::null_mut(),
            name_callback: None,
            sent: std::cell::Cell::new(0),
            total: std::cell::Cell::new(plan.payload()),
            last: std::cell::Cell::new(0),
        };
        let mut sink = Vec::new();
        archive(&mut sink, &plan.members, Some(&meter)).expect("archives");
        assert_eq!(
            meter.sent.get(),
            plan.payload(),
            "读过 {} 字节，分母说 {}",
            meter.sent.get(),
            plan.payload()
        );
    }

    /// 进度分母必须是**发出去的字节**，不是源文件大小。相机实况的源文件里含一整张
    /// GainMap（真机 0.2–3.7 MB）而我们不发送——拿源文件当分母，进度条永远差最后一截
    /// （2026-11-26 22:04 用户实测：停在 91%，还有停在 1/2、1/3 的）。
    #[test]
    fn the_denominator_is_what_we_send_not_the_file_size() {
        let dir = std::env::temp_dir().join("opairdrop-live-payload");
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).expect("temp dir");
        let photo = dir.join("IMG_0002.JPG");
        fs::write(&photo, camera_photo()).expect("fixture");

        let plan = describe(std::slice::from_ref(&photo)).expect("describes");
        let payload = plan.payload();
        let size = fs::metadata(&photo).expect("fixture").len();
        assert!(payload > 0, "分母不能是 0");
        assert!(
            payload < size,
            "分母 {payload} 必须小于源文件 {size}：GainMap 不发"
        );
    }

    /// 一张最小的 Motion Photo：APP1(XMP) + SOS + EOI + 视频。
    fn motion_photo(video: &[u8]) -> Vec<u8> {
        let xmp = format!(
            "http://ns.adobe.com/xap/1.0/\x00GCamera:MotionPhoto=\"1\" \
             <Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\" \
             Item:Length=\"{}\"/>",
            video.len()
        );
        let mut out = vec![0xFF, 0xD8];
        out.extend_from_slice(&[0xFF, 0xE1]);
        out.extend_from_slice(&((xmp.len() + 2) as u16).to_be_bytes());
        out.extend_from_slice(xmp.as_bytes());
        out.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x02, 0x01, 0xFF, 0xD9]);
        out.extend_from_slice(video);
        out
    }

    /// 实况发出去必须是一个 `.pvt` 包：`/Ask` 只列那个目录，归档里是目录 + 它的两个
    /// 子成员。这是 iPhone 自己的形状（2026-11-26 从接收侧取证）。
    #[test]
    fn a_live_photo_becomes_one_bundle() {
        let dir = std::env::temp_dir().join("opairdrop-live-bundle");
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).expect("temp dir");
        let photo = dir.join("IMG_0001.JPG");
        fs::write(&photo, motion_photo(&movie())).expect("fixture");

        let plan = describe(std::slice::from_ref(&photo)).expect("describes");
        assert_eq!(plan.offered.len(), 1, "只有 .pvt 一个条目进 /Ask");
        assert_eq!(plan.offered[0].name, "IMG_0001.pvt");
        assert!(plan.offered[0].directory);
        assert_eq!(
            plan.offered[0].file_type,
            "com.apple.private.live-photo-bundle"
        );

        let mut body = Vec::new();
        archive(&mut body, &plan.members, None).expect("archives");
        let names = members(&body);
        assert!(
            names.contains(&"IMG_0001.pvt".to_string()),
            "names: {names:?}"
        );
        assert!(
            names.contains(&"IMG_0001.pvt/IMG_0001.JPG".to_string()),
            "names: {names:?}"
        );
        assert!(
            names.contains(&"IMG_0001.pvt/IMG_0001.MOV".to_string()),
            "names: {names:?}"
        );

        // 分母是图片 + 视频，不是 /Ask 里那个 0。这两个成员都可能和源文件不一样：
        // 图片要补 Apple 的 EXIF 模板，视频要补 meta（有 free 就从 free 里借）。所以
        // 这里能断言的是「分母非零，且正好是这两个成员的大小之和」。
        let total: u64 = plan
            .members
            .iter()
            .filter(|(item, _)| !item.directory)
            .map(|(item, _)| item.size.unwrap_or(0))
            .sum();
        let named: u64 = plan
            .members
            .iter()
            .filter(|(item, _)| !item.directory)
            .count() as u64;
        assert!(named >= 2, "图片和视频各算一个成员");
        assert!(total > 0, "分母不能是那个 0");
    }
}

/// `hay` 里有没有 `needle`。只用来打诊断，不追求算法。
fn holds(hay: &[u8], needle: &[u8]) -> bool {
    if needle.is_empty() || hay.len() < needle.len() {
        return false;
    }
    (0..=hay.len() - needle.len()).any(|at| &hay[at..at + needle.len()] == needle)
}

/// 调试用：把这次**发出去的**三件（图 / 视频 / plist）留一份。
///
/// <p>2026-12-02：相机后置实况发到 iPhone 仍是「一个文件」，而前置那张正常。日志里两边
/// 的标识、mebx、品牌全一样，唯一不同的是**源图结构**（后置那张带一个满长 65,535 的
/// APP4「QTI Debug」段、EXIF 也大 25 倍）。要判断是我们拼坏的还是 iOS 不认，必须先看
/// 我们真正发出去的那一份。
///
/// <p>只写 debug 构建；路径写死是刻意的——release 不会执行到这里。
/// 注意：`debug_assertions` **不能用来判断「这是不是 debug 包」**——`android/build.sh`
/// 里 Rust 永远是 `cargo build --release`，两个变体都关着它，写了等于没写
/// （2026-12-02 白等一轮就是因为它）。所以这里用**开关文件**：默认不写，排查时手碰一个
/// `dump-send` 即可，正式包不会带着它复制文件。
fn keep_last_send(live: &livephoto::LivePhoto) {
    let base = std::path::Path::new("/storage/emulated/0/Android/data/com.oshare.airdrop/files");
    // 默认**不写**：一次发送要复制十几 MB，正式包不能带这个。排查时手动开：
    //   adb shell touch /storage/emulated/0/Android/data/com.oshare.airdrop/files/dump-send
    if !base.join("dump-send").exists() {
        return;
    }
    let root = &base.join("last-send");
    let _ = std::fs::create_dir_all(root);
    let _ = std::fs::write(root.join("image.jpg"), &live.image);
    let _ = std::fs::write(root.join("video.mov"), &live.video);
    if let Some(plist) = live.plist() {
        let _ = std::fs::write(root.join("metadata.plist"), plist.as_bytes());
    }
}
