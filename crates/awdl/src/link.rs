//! What moves between the tunnel and the radio, and when.
//!
//! # The two directions
//!
//! * **Up:** a packet the kernel wrote to the tunnel is wrapped in an AWDL data frame and
//!   handed to the radio.
//! * **Down:** a frame the radio received is unwrapped and written to the tunnel, where
//!   the kernel's IPv6 stack — and above it this project's own TCP listener — does the
//!   rest.
//!
//! Nothing in between is protocol-aware. The link carries IPv6 and does not look past its
//! header, which is the property that lets [`crate::frame`] be the only module that knows
//! what an AWDL data frame is.
//!
//! # Filtering
//!
//! A monitor interface hands up every frame on the channel, including frames between two
//! other nodes and echoes of this node's own transmissions. Three tests, in this order:
//!
//! 1. **Echo** — address 2 is this node. A monitor tap that reports what it sent would
//!    otherwise put every packet back into the kernel it came from.
//! 2. **Not ours** — address 1 is neither this node nor a group. Someone else's
//!    conversation, and delivering it would answer for a node that is not us.
//! 3. **Not IPv6** — a management or action frame, counted and dropped.
//!
//! # Timing
//!
//! Two clocks, and getting either wrong costs the link silently.
//!
//! **Presence.** A PSF goes out every [`PSF_INTERVAL_TU`] time units and a MIF at the
//! middle of every slot, for as long as the link is up. The two are not interchangeable:
//! a PSF carries the clock and nothing else, and AWDL-17 has a peer refuse to treat a
//! sender as a node at all until it has a name for it. A run that announces the name once
//! at the start works only for peers that were already listening.
//!
//! **Data.** A slot is [`SLOT_TU`] time units wide and a peer is not in its receive window
//! for all of it. A frame sent at a phase of the slot the peer is asleep for is simply not
//! heard, and the cost is a whole slot before the same data is tried again — measured here
//! at three replies out of twenty before the queue below existed. So data frames are
//! queued and released only inside the window, never sent straight from the tunnel path.
//!
//! Which part of the slot that window is in is not a constant: a phase offset swept across
//! seven values found no peak at all, so a small packet goes into all four availability
//! windows of the slot, one AW apart. Four chances against one is the difference between a
//! link that delivers one ping in six and one that carries a handshake; the predecessor
//! measured exactly that, and [`AW_BURST`] records it.

use core::fmt;
use std::borrow::Cow;
use std::collections::VecDeque;
use std::io;

use crate::action::{self, NodeInfo};
use crate::frame::{self, Inbound};
use crate::mac::Mac;
use crate::schedule::{MapVerdict, Schedule, AW_PERIOD_TU, PSF_INTERVAL_TU, SLOTS, SLOT_TU, TU_US};

/// The radio, as this layer needs it: raw 802.11 frames in and out.
pub trait Radio {
    /// One frame, or `None` when nothing is waiting.
    fn recv(&mut self, buf: &mut [u8]) -> io::Result<Option<usize>>;

    /// Whether the radio has frames already buffered in userspace (e.g., from a prior
    /// `recvmmsg` batch) that should be drained before blocking in `poll`.
    fn has_buffered_rx(&self) -> bool {
        false
    }

    /// Hand one frame to the driver. A frame that is refused is not an error worth
    /// stopping for: the next presence frame will be along in 110 time units.
    fn send(&mut self, frame: &[u8]) -> io::Result<()>;

    /// Hand a batch of frames to the driver in as few syscalls as possible.
    /// Returns how many frames from the front of `frames` were accepted before
    /// stopping; returns `Err` only when zero frames were accepted.
    fn send_batch(&mut self, frames: &[Vec<u8>]) -> io::Result<usize> {
        let mut sent = 0;
        for frame in frames {
            match self.send(frame) {
                Ok(()) => sent += 1,
                Err(err) => {
                    if sent > 0 {
                        return Ok(sent);
                    }
                    return Err(err);
                }
            }
        }
        Ok(sent)
    }
}

/// The tunnel, as this layer needs it: bare IPv6 packets in and out.
pub trait Tunnel {
    /// One packet, or `None` when nothing is waiting.
    fn recv(&mut self, buf: &mut [u8]) -> io::Result<Option<usize>>;

    /// Whether the tunnel still has segmented GSO packets buffered in userspace
    /// that must be drained before blocking in `poll`.
    fn has_buffered_tx(&self) -> bool {
        false
    }

    /// Hand one packet to the kernel.
    fn send(&mut self, packet: &[u8]) -> io::Result<()>;
}

/// What has crossed the link, in totals a status line can print.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct Stats {
    /// Pure TCP ACKs sent with their window zeroed ahead of a peer departure
    /// (see [`Link::set_ack_park`]).
    pub park_acks: u64,
    /// Original ACKs re-sent after the peer came back, to reopen the window.
    pub park_reopens: u64,
    /// Departures predicted from the peer's map that it did not take: it was heard on
    /// this channel inside the absence. Each one stops parking for that peer for a while.
    pub park_mispredicts: u64,
    /// IPv6 packets wrapped and transmitted.
    pub tx_packets: u64,
    /// Bytes of IPv6 payload transmitted, before framing.
    pub tx_bytes: u64,
    /// Data frames handed to the radio.
    ///
    /// Apart from [`Stats::tx_packets`] because the two answer different questions: a
    /// packet is one packet however many copies of it go out, and a counter that cannot
    /// show the copies cannot show that the repetition across the slot ran at all.
    pub tx_frames: u64,
    /// Data frames accepted from the radio and written to the tunnel.
    pub rx_packets: u64,
    /// Bytes of IPv6 payload received.
    pub rx_bytes: u64,
    /// Frames from this node, dropped as echoes.
    pub rx_echo: u64,
    /// Frames between other nodes, dropped as not ours.
    pub rx_not_ours: u64,
    /// Well-formed frames that were not IPv6 data.
    pub rx_other: u64,
    /// Frames that did not parse at all.
    pub rx_malformed: u64,
    /// Presence frames sent.
    pub presence: u64,
    /// Of those, the ones that named the host: the mid-slot MIFs.
    ///
    /// Counted apart from [`Stats::presence`] because the two are not interchangeable to a
    /// peer. A PSF tells it where our clock is; only a MIF tells it who we are, and a run
    /// whose `psf` climbs while `mif` stays at its opening value is a run that is
    /// announcing itself to nobody.
    pub mif: u64,
    /// Presence frames from the peer that the clock was adopted from.
    pub anchored: u64,
    /// Anchors abandoned because the device they named went silent.
    ///
    /// The counter that would have made this defect visible at 03:40 rather than at 09:00.
    /// A run whose `anchored` has stopped climbing while `rx_other` keeps rising is hearing
    /// peers and refusing every one of them, and this number is what tells that apart from
    /// the peers having genuinely left: it only rises when the release rule ran.
    pub anchor_released: u64,
    /// Frames the radio refused.
    pub tx_errors: u64,
    /// Packets dropped for want of queue space while waiting for a window.
    ///
    /// Separate from [`Stats::tx_errors`] because the two say opposite things: an error
    /// is the radio rejecting a frame it was handed, a drop is a frame never built
    /// because the offered load outran the slot.
    pub tx_dropped: u64,
    /// Packets the kernel refused.
    pub rx_errors: u64,
    /// Peer maps accepted and now gating transmission.
    pub maps_adopted: u64,
    /// Peer maps that agreed but arrived inside the hold interval.
    pub maps_held: u64,
    /// Peer maps naming no slot on this channel, refused.
    ///
    /// Not a cosmetic counter: a hop between channels shows up here first, and a run
    /// whose `held` climbs while `adopted` stays at one is a peer whose map is flapping
    /// between the shapes it announces.
    pub maps_refused: u64,
    /// Frames released by the live-peer override rather than by the peer's map.
    ///
    /// The count that says whether [`PEER_LIVE_US`] is doing anything. Its value alone is
    /// not a result — a link carrying no traffic in the receive direction has nothing to
    /// override — but `live` at zero while `wait` still shows a long tail means the gate is
    /// not being reached by the path that was supposed to open it, and that is worth knowing
    /// before the constant is made bigger.
    pub tx_live: u64,
    /// Outbound TX ADDBA Request action frames sent to open peer RX BlockAck windows.
    pub tx_addba_req: u64,
    /// Accepted (status=0) ADDBA Response frames received for our outbound TX BA.
    pub tx_addba_ok: u64,
    /// Total microseconds between a packet entering the queue and its first copy going
    /// out, summed over packets.
    ///
    /// **This is the whole of this node's share of a round trip.** The kernel writes an
    /// acknowledgement the instant a segment lands in the tunnel; the peer cannot send
    /// again until that acknowledgement is on the air. Whatever happens between those two
    /// instants — waiting for a window this node owns, queueing behind a copy that is not
    /// due yet — is read by the peer as its own latency, and there is no way for it to
    /// tell the difference.
    ///
    /// Measured 2026-11-15 rather than assumed: a run at 102 KB/s spent 24.4 ms per two
    /// segments, and the question this answers is whether that is ours or the phone's.
    pub tx_wait_sum_us: u64,
    /// The longest single wait, which is what a stalled window looks like.
    pub tx_wait_max_us: u64,
    /// How many waits are in the sum.
    pub tx_wait_n: u64,
    /// Those waits, bucketed by [`WAIT_BUCKETS_US`]; the last bucket is "over the top".
    pub tx_wait_buckets: [u64; 7],
}

/// Outcome of one non-blocking read step on a radio or tunnel descriptor.
///
/// Distinguishes "a packet was read and discarded (echo, beacon, action frame, non-IPv6)"
/// from "the socket is currently empty (`WouldBlock`)", so a caller draining up to `DRAIN`
/// frames does not abort the drain on the first echo or beacon.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Step {
    /// A frame/packet was read and forwarded (or queued).
    Forwarded,
    /// A frame/packet was read and intentionally discarded (echo, beacon, action frame, etc.).
    Discarded,
    /// The underlying non-blocking descriptor had no frame available (`WouldBlock`).
    Empty,
}

impl fmt::Display for Stats {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "tx={}p/{}B/{}f rx={}p/{}B echo={} foreign={} other={} bad={} psf={} mif={} anchored={} released={} txerr={} drop={} rxerr={} maps={}/{}/{} live={}",
            self.tx_packets,
            self.tx_bytes,
            self.tx_frames,
            self.rx_packets,
            self.rx_bytes,
            self.rx_echo,
            self.rx_not_ours,
            self.rx_other,
            self.rx_malformed,
            self.presence,
            self.mif,
            self.anchored,
            self.anchor_released,
            self.tx_errors,
            self.tx_dropped,
            self.rx_errors,
            self.maps_adopted,
            self.maps_held,
            self.maps_refused,
            self.tx_live
        )?;
        if self.park_acks > 0 {
            write!(
                f,
                " park={}/{}/{}",
                self.park_acks, self.park_reopens, self.park_mispredicts
            )?;
        }
        // Silent until something has actually been sent: a link that has never carried a
        // packet should not print a row of zeroes that reads like a measurement.
        if let Some(avg) = self.tx_wait_sum_us.checked_div(self.tx_wait_n) {
            let buckets: Vec<_> = self.tx_wait_buckets.iter().map(u64::to_string).collect();
            write!(
                f,
                " wait={}us/{}us x{} [{}]",
                avg,
                self.tx_wait_max_us,
                self.tx_wait_n,
                buckets.join(",")
            )?;
        }
        Ok(())
    }
}

impl Stats {
    /// File one packet's wait under the bucket it belongs to.
    fn record_wait(&mut self, wait_us: u64) {
        self.tx_wait_sum_us += wait_us;
        self.tx_wait_n += 1;
        self.tx_wait_max_us = self.tx_wait_max_us.max(wait_us);
        let slot = WAIT_BUCKETS_US
            .iter()
            .position(|&edge| wait_us < edge)
            .unwrap_or(WAIT_BUCKETS_US.len());
        self.tx_wait_buckets[slot] += 1;
    }
}

/// How many consecutive whole-slot phase errors to refuse before one is believed.
///
/// A whole slot of error says the frame was read a slot after it arrived — this loop's
/// own queue, not the peer's clock. Adopting that reading aims the next frame a slot off
/// the peer's window and holds it there until the following sample undoes it, which is
/// exactly the stall a transfer shows as a pause. Refusing forever is the other failure:
/// a clock that can never move again is a link that drifts out of phase and stays there,
/// so the refusal is bounded rather than permanent.
const ANCHOR_REJECT_LIMIT: u8 = 8;

/// Sub-slot phase jump threshold (in TU) rejected as transient RX-queue delay once anchored.
///
/// Under 40+ MB/s TX load, a PSF/MIF frame can sit in the socket buffer for 15–25 ms before
/// `awdld` reads it, reporting `err = 17..24 TU` (`< SLOT_TU / 2`). Adopting that single
/// delayed reading shifts `base_us` by ~20 ms and causes the next slot-7->8 boundary to spill
/// into channel 6. Rejecting up to `ANCHOR_JITTER_LIMIT` consecutive outliers keeps the clock
/// locked while still converging within ~330 ms on a genuine phase step.
const ANCHOR_JITTER_TU: u32 = 6;
const ANCHOR_JITTER_LIMIT: u8 = 3;

/// How long the node whose clock is kept may stay silent before the anchor is released.
///
/// A live peer sends a presence frame every [`PSF_INTERVAL_TU`](crate::schedule::PSF_INTERVAL_TU)
/// — 110 time units, about 113 ms — so two seconds is eighteen missed frames. That is not a
/// scheduling hiccup, it is a device that has gone; and it is short enough that a phone
/// whose AWDL address was re-randomised while this daemon was up is followed again before
/// the share sheet that opened on it finishes scanning.
///
/// Without a release the anchor is a one-way door. `peer` is set from the first action
/// frame the process ever hears and, before this constant existed, was never cleared: a
/// run that started at 03:35 and locked onto a phone one minute later was still naming
/// that phone at 09:00, having dropped every one of the ~12 presence frames per second
/// arriving from the device actually in the room. The visible symptom is not silence but
/// a link that looks healthy — `err` frozen at its last good value, `phy` correct,
/// `txerr=0`, a rising frame count — while every frame it permits goes out in one of the
/// two slots of sixteen that the departed peer's map left open, at whatever phase drift
/// has put there by now.
const PEER_SILENCE_US: u64 = 2_000_000;

/// How long a peer heard on the channel stays eligible for Layer-2 Directed Multicast
/// Service (IEEE 802.11v DMS: wrapping IPv6 `ff02::` multicast inside unicast 802.11 QoS
/// Data frames so AP-mode `passthru_fwtype=1` bypasses WCN7861 CABQ discard and delivers
/// mDNS announcements, `TTL=0` goodbyes, and NDP Neighbor Solicitations over `dp_tx` with
/// hardware 802.11 ACK).
const DMS_PEER_TTL_US: u64 = 6_000_000;
const DMS_PEER_CAP: usize = 8;

/// How long a data frame just received is treated as proof that its sender is on this
/// channel, and may therefore be answered outside the peer's own slot map.
///
/// The map is a *forecast*: it says where the peer expects to be in each of sixteen slots,
/// and it is believed only after three agreeing announcements, held for
/// [`SEQ_HOLD_US`](crate::schedule::SEQ_HOLD_US), and it moves as the phone's own timers
/// move it. A data frame is not a forecast. It arrived here, on the channel this node
/// never leaves, so its sender's radio was on this channel at the instant it was sent.
///
/// For the acknowledgements this crate sends, that fact outranks the map every time: the
/// peer cannot send its next segment until our ack is on the air, and the map can hold
/// that ack for seven slots. Measured on a phone the daemon was talking to on 2026-11-21:
/// of 461 packets, **326 (70.7%) waited more than 16 ms** for a window, the average was
/// 119 ms and the longest **492 ms** — half a sequence, because at the time the believed
/// map named only two slots of sixteen on this channel. Those waits are what the far end
/// reads as its own round trip, and they cap the receive direction long before the radio
/// does.
///
/// The window is one burst period, not one slot. The phone's bursts arrive every 24.45 ms
/// (see `AW_PERIOD_TU` for where that number comes from), so a frame from it is a frame
/// from a sender that is mid-stream; a whole slot would keep the gate open for 27 ms after
/// the last frame, which is most of a slot spent talking to a receiver that may already
/// have left for its channel-6 slot. 25 ms is one period of evidence and no more.
const PEER_LIVE_US: u64 = 25_000;

/// 听见一台陌生对端之后，多久之内把 MIF 补出去。
///
/// MIF 才带名字和身份（AWDL-17），PSF 只带时钟：对端要等我们的下一个 MIF 才确认我们
/// 「是一个节点」，而 MIF 原本排在 PSF 之后的半个时隙（约 56 ms）。2026-11-30 参考
/// houji-airdrop 的 `fast_discovery`（其 `FAST_MIF_COOLDOWN_US = 20 ms`）：听见陌生对端
/// 的那一刻就把这一发提前，让它的扫描窗口一到就拿到我们的身份，而不是等下一轮。
const FAST_MIF_DELAY_US: u64 = 20_000;

/// AWDL-16: how far clear of the slot edge at its head a unicast frame must stay.
///
/// The number is the protocol's, not a tuning knob. A frame that starts before it lands
/// while the peer is still closing out the previous slot.
const UNICAST_GUARD_TU: u8 = 3;

/// The same for a frame addressed to a group.
///
/// Wider because every listener's clock differs from ours by a different amount, and a
/// multicast frame has no ack to tell us it landed.
const MULTICAST_GUARD_TU: u8 = 16;

/// The last time unit inside a slot a frame may start in.
///
/// Eight TU short of the edge, so the frame and the ack it draws both finish before the
/// boundary. The predecessor measured its way up from fourteen to fifty-six; the peer stays
/// awake for nearly the whole slot, and the limit is our own airtime, not its window.
const WINDOW_LAST_TU: u8 = 56;

/// Wider guards used *only* on actual off-channel boundaries (e.g. slot 7 -> ch6 slot 8 -> slot 9):
/// live logs on OnePlus 13 + iPhone show `err` (clock offset) swinging up to ±10 TU, while
/// WCN7861 hardware DP TX TQM backlog (`enq - comp`) reaches 770–1,400 MSDUs (17–24 ms of air)
/// at 65–80 MB/s. Stopping at TU 40 (24 TU = 24.6 ms before ch6) and resuming at TU 6 lets
/// hardware TQM drain completely before ch6 without firing 128-MSDU PPDUs into an off-channel slot.
const OFF_CHAN_START_TU: u8 = 6;
const OFF_CHAN_LAST_TU: u8 = 40;

/// How many frames one window will carry before the rest wait for the next.
///
/// Not an airtime bound — [`Link::flush`] stops by itself when the window's airtime runs
/// out, and the frames this limit actually governs are the small ones, which cost almost
/// none. Sixteen was chosen for a link whose traffic was a handshake. A receiving transfer
/// is a stream of acknowledgements instead: about 280 a second, against one window every
/// slot (65.5 ms) — sixteen windows a second, so sixteen frames each is 245 and short of
/// what arrives. Thirty-two leaves the room the acknowledgements need.
const WINDOW_FRAMES: usize = 512;

/// How many availability windows of one slot a small packet is repeated into.
///
/// A slot is four AWs and the guard puts every frame in the first one. Which of the four
/// a peer is listening in is not constant — a constant phase offset was swept across seven
/// values and found no peak at all — so the same packet is sent in all four, one AW apart,
/// and one of them lands. The predecessor's log settled this beyond argument: a relayed SYN
/// left at 38.112 and the peer's SYN-ACK came back at 63.794, twenty-five seconds and eight
/// kernel retransmissions later, while a single UDP datagram sent a second earlier came
/// back as an ICMP port-unreachable within the second. Each frame was heard only if it fell
/// in one of the four windows, and one frame per event meant three were never tried.
const AW_BURST: u8 = 4;

/// The size below which a packet is repeated across the slot.
///
/// Not the header-only line, which was tried first and failed: the 281-byte segment
/// carrying `POST /Discover` was handed over three times four hundred milliseconds apart
/// and never acknowledged. A handshake is not only its SYN — it is a thousand bytes of
/// records in each direction, every one as unrepeated as the SYN was. Four hundred and
/// ninety-six covers the discovery exchange and stops short of the 1.4 KB segments a file
/// transfer uses, where a duplicate really is air spent on bytes the peer already has.
///
/// Public because the daemon prints it beside the configured copy count: a sweep that
/// reads back "copies=4 over=496B" needs both halves to say what a run actually did.
pub const BURST_MAX: usize = 496;

/// The most copies a slot can hold, so the most [`AW_BURST`] may be raised to.
///
/// Four, one per availability window. A fifth copy could only be a copy in the next slot,
/// and the next slot is the one thing the window arithmetic cannot promise: the peer's own
/// map puts five of its sixteen slots on the social channel, and the rest elsewhere. Asking
/// for more than four is asking for a copy whose window nobody can name.
const BURST_LIMIT: u8 = SLOT_TU / AW_PERIOD_TU;

/// How many wrapped frames may wait for their window before new ones are dropped.
///
/// Bounded because the far side of this queue is a TCP stream that will retransmit
/// anything lost: a deeper queue buys delay, not throughput, and on a link that stalls for
/// a slot at a time it buys a stall's worth of stale data.
const QUEUE_LIMIT: usize = 4096;

/// The edges of the queue-wait histogram, in microseconds.
///
/// Eight milliseconds is the one that matters: a wait shorter than that is a frame that
/// caught the window already open, and a wait longer than it is a frame that missed one.
/// At the slot length — 65.5 ms, sixteen windows a second — a missed window costs at
/// least a guard's worth of the next slot, so the two populations do not overlap and the
/// split between them says which is happening without anyone having to reason about it.
const WAIT_BUCKETS_US: [u64; 6] = [500, 1_000, 2_000, 4_000, 8_000, 16_000];

/// Returns `true` when a radio TX error is transient socket/qdisc backpressure
/// (`WouldBlock` or `ENOBUFS`) rather than a permanent descriptor failure.
fn is_tx_backpressure(err: &io::Error) -> bool {
    #[cfg(any(target_os = "linux", target_os = "android"))]
    let enobufs = err.raw_os_error() == Some(libc::ENOBUFS);
    #[cfg(not(any(target_os = "linux", target_os = "android")))]
    let enobufs = false;
    err.kind() == io::ErrorKind::WouldBlock || enobufs
}

/// The guard a frame of this class has to keep from the head of a slot.
fn guard_tu(group: bool) -> u8 {
    if group {
        MULTICAST_GUARD_TU
    } else {
        UNICAST_GUARD_TU
    }
}

/// Outbound large established TCP data packets required before small tail segments to the
/// same peer drop from `AW_BURST` (4×) to 1 copy and honor `bulk_data` off-channel gating.
///
/// 16 segments (~22 KiB) stays above TLS handshake + `/Discover` + typical `/Ask` requests
/// so handshakes retain 4× slot redundancy, while `/Upload` enters bulk mode in <1 ms.
const TX_BULK_STREAK_MIN: u16 = 16;

/// How long an active outbound bulk TCP stream holds single-copy tail-segment suppression
/// after its last `> BURST_MAX` segment.
const TX_BULK_HOLD_US: u64 = 500_000;

/// Returns `true` when `packet` is an IPv6 TCP segment carrying application payload on an
/// established connection (no SYN/FIN/RST).
fn is_established_tcp_data(packet: &[u8]) -> bool {
    if packet.len() < 60 || packet[0] >> 4 != 6 || packet[6] != 6 {
        return false;
    }
    let payload_len = u16::from_be_bytes([packet[4], packet[5]]) as usize;
    if payload_len < 20 || 40 + payload_len > packet.len() {
        return false;
    }
    let tcp = &packet[40..40 + payload_len];
    let hdr_len = ((tcp[12] >> 4) as usize) * 4;
    if hdr_len < 20 || hdr_len >= payload_len {
        return false;
    }
    // SYN (0x02), FIN (0x01), RST (0x04) keep burst redundancy.
    (tcp[13] & 0x07) == 0
}

/// How many copies a packet of this size gets, when `burst` is the configured count and
/// the link has air to spare. See [`Link::copies_now`] for the state that overrides it.
fn copies_for(packet_len: usize, burst: u8) -> u8 {
    if packet_len <= BURST_MAX {
        burst
    } else {
        1
    }
}

/// Parsed metadata for a pure IPv6 TCP ACK (no payload, no SYN/FIN/RST/URG).
///
/// Two sub-kinds:
/// - **Plain cumulative ACK (`!has_sack`)**: a newer cumulative ACK on the same 4-tuple
///   completely supersedes any older pure ACK still waiting in the transmit queue (including
///   remaining `--burst` copies), while the newest ACK retains its tail burst redundancy.
/// - **SACK ACK (`has_sack`)**: signals packet loss, so its first copy is never dropped by a
///   newer SACK ACK, *but* it must never amplify 4× across a loss event — 100 SACK ACKs/s × 4
///   burst copies overflows the 64-slot WMI mgmt TX ring (`errors=720`, aborting transfers at
///   ~25 s). Therefore a SACK ACK evicts any already-sent repeat copies of older ACKs on the
///   same flow and caps its own redundancy at 2 copies when idle (1 when the queue is busy).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct PureTcpAck {
    src: [u8; 16],
    dst: [u8; 16],
    src_port: u16,
    dst_port: u16,
    ack_seq: u32,
    window: u16,
    has_sack: bool,
}

impl PureTcpAck {
    fn parse(packet: &[u8]) -> Option<Self> {
        if packet.len() < 60 || packet[0] >> 4 != 6 || packet[6] != 6 {
            return None;
        }
        let payload_len = u16::from_be_bytes([packet[4], packet[5]]) as usize;
        if payload_len < 20 || 40 + payload_len > packet.len() {
            return None;
        }
        let tcp = &packet[40..40 + payload_len];
        let hdr_len = ((tcp[12] >> 4) as usize) * 4;
        if hdr_len < 20 || hdr_len != payload_len {
            return None;
        }
        // Only pure ACK (no FIN/SYN/RST/PSH/URG).
        if (tcp[13] & 0x3f) != 0x10 {
            return None;
        }
        let mut has_sack = false;
        let mut opt = 20;
        while opt < hdr_len {
            match tcp[opt] {
                0 => break,
                1 => opt += 1,
                kind => {
                    if opt + 1 >= hdr_len {
                        return None;
                    }
                    let olen = tcp[opt + 1] as usize;
                    if olen < 2 || opt + olen > hdr_len {
                        return None;
                    }
                    if kind == 5 {
                        has_sack = true;
                    }
                    opt += olen;
                }
            }
        }
        let mut src = [0u8; 16];
        let mut dst = [0u8; 16];
        src.copy_from_slice(&packet[8..24]);
        dst.copy_from_slice(&packet[24..40]);
        Some(PureTcpAck {
            src,
            dst,
            src_port: u16::from_be_bytes([tcp[0], tcp[1]]),
            dst_port: u16::from_be_bytes([tcp[2], tcp[3]]),
            ack_seq: u32::from_be_bytes([tcp[8], tcp[9], tcp[10], tcp[11]]),
            window: u16::from_be_bytes([tcp[14], tcp[15]]),
            has_sack,
        })
    }

    fn same_flow(self, other: Self) -> bool {
        self.src == other.src
            && self.dst == other.dst
            && self.src_port == other.src_port
            && self.dst_port == other.dst_port
    }

    fn supersedes(self, older: Self) -> bool {
        if !self.same_flow(older) || self.has_sack {
            return false;
        }
        let diff = self.ack_seq.wrapping_sub(older.ack_seq) as i32;
        if older.has_sack {
            // A plain cumulative ACK strictly past the hole supersedes earlier SACK ACKs.
            return diff > 0;
        }
        diff > 0 || (diff == 0 && self.window > older.window)
    }
}

/// Rewrites the TCP window of an IPv6 packet whose next header is TCP (what
/// [`PureTcpAck::parse`] accepted) and patches the checksum incrementally (RFC 1624).
/// Returns `false` and leaves the packet alone when it is not that shape.
fn set_tcp_window(packet: &mut [u8], window: u16) -> bool {
    if packet.len() < 60 || packet[0] >> 4 != 6 || packet[6] != 6 {
        return false;
    }
    let old = u16::from_be_bytes([packet[54], packet[55]]);
    if old == window {
        return true;
    }
    let check = u16::from_be_bytes([packet[56], packet[57]]);
    // HC' = ~(~HC + ~m + m')
    let mut sum = u32::from(!check) + u32::from(!old) + u32::from(window);
    while sum >> 16 != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    let new_check = !(sum as u16);
    packet[54..56].copy_from_slice(&window.to_be_bytes());
    packet[56..58].copy_from_slice(&new_check.to_be_bytes());
    true
}

/// Flows whose window was closed for one departure of the anchor peer, with the ACK that
/// reopens each (the newest sent, as the kernel wrote it), and the state of the reopen.
struct Park {
    peer: Mac,
    departs_at_us: u64,
    returns_at_us: u64,
    acks: Vec<(PureTcpAck, Mac, Vec<u8>)>,
    /// A frame from `peer` arrived well inside the predicted absence: its map is stale and
    /// it is here, so the reopen goes now rather than at the predicted return.
    heard_back: bool,
    /// Reopen copies sent so far, when the first went and when the next is due.
    reopen_sent: u8,
    first_reopen_us: u64,
    next_reopen_us: u64,
}

/// A pure ACK sent with its window closed, by its index in a `sendmmsg` batch: the
/// flow, the packet as the kernel wrote it, and the absence (departure, return) it closes.
type BatchPark = (usize, PureTcpAck, Vec<u8>, (u64, u64));

/// How recently bulk data must have arrived from the anchor peer for a departure to be
/// worth parking for: it is the sender's window that is at stake.
const PARK_RX_RECENT_US: u64 = 100_000;
/// A frame at least this long from the peer counts as bulk data.
const PARK_RX_BULK_BYTES: usize = 1_000;
/// Only absences at least this long are parked for. XNU's retransmission timer cannot go
/// below about 230 ms (30 ms `TCPTV_REXMTMIN` + 200 ms slop), so a shorter absence — an
/// iPhone's single ch 6 slot, 65.5 ms — never fires it and closing the window would be
/// pure cost.
const PARK_MIN_ABSENCE_US: u64 = 200_000;
/// Zero-window ACKs elicit no data, so they may go later in the departure slot than
/// ordinary traffic ([`OFF_CHAN_LAST_TU`]): up to this TU, eight short of the boundary.
const PARKED_ACK_LAST_TU: u8 = WINDOW_LAST_TU;
/// The reopen goes this many TU after the peer's return boundary: a tiny frame, no head
/// guard ([`OFF_CHAN_START_TU`]) needed, and every TU of it is a TU the sender sits idle.
const REOPEN_AT_TU: u8 = 1;
/// Spacing between reopen copies until bulk data from the peer shows one was heard.
///
/// Longer than the sender's answer: the MacBook's first new data came 4.2–5.0 ms after
/// the reopen, and mid-run echo lag is 5.0 ms median, 7.7 ms p90. A copy sent sooner
/// reaches a sender that has data outstanding again as a duplicate ACK, and three of
/// those are a fast retransmit on a stack without RACK.
const REOPEN_RETRY_US: u64 = 10_000;
/// After this many unanswered copies the retries slow down to [`REOPEN_SLOW_RETRY_US`].
/// They never stop before [`PARK_FORGET_US`]: a lost reopen leaves the sender in persist,
/// whose first probe is 5 s away, and a parked sender retransmits nothing on its own.
const REOPEN_FAST: u8 = 3;
const REOPEN_SLOW_RETRY_US: u64 = 30_000;
/// Two departures this close are the same one, re-derived after a clock re-follow.
const SAME_DEPARTURE_US: u64 = 5_000;
/// "Well inside the absence" for [`Park::heard_back`]: frames stamped just past the
/// predicted departure are the peer's last ones, arriving through our ~1.5 ms grid offset.
const HEARD_BACK_AFTER_US: u64 = 15_000;
/// A park is given up this long after its departure; the peer went away or its map changed
/// beyond recognition. One last reopen is sent first. Longer than XNU's first persist
/// probe (5 s), which is what would otherwise be left to reopen it.
const PARK_FORGET_US: u64 = 10_000_000;
/// Data frames count as "still here" only this long after the predicted departure: a
/// sequence hole at the end of a run can hold the frames behind it in receive reorder for
/// ~100 ms and release them into the absence.
const HEARD_BACK_DATA_AFTER_US: u64 = 150_000;
/// A peer that was heard inside an absence its map predicted is not parked for this long.
///
/// Measured 2026-12-15: an iPhone Air sending to a OnePlus 15T stayed on 149 for over a
/// second past a departure its map announced (Apple extends presence while it has data),
/// took the zero window, drained its queue and sat idle; with the reopen aimed at the
/// predicted return it stalled for up to 10 s (its persist probe). A MacBook in the same
/// setup left exactly on its map. Prediction is only trusted per peer, by observation.
const PARK_DISTRUST_US: u64 = 60_000_000;
/// Flows tracked per departure. Bulk receive is one or two; this only bounds memory.
const PARK_FLOWS_MAX: usize = 8;

/// A packet waiting for the slot phases that may carry it.
struct Pending {
    /// The IPv6 packet, still unwrapped.
    ///
    /// Held unbuilt because every copy carries a fresh sequence number: three copies of one
    /// number are discarded as duplicates one layer above the radio, which would look
    /// exactly like three windows that were tried and did not work.
    packet: Vec<u8>,
    /// Where it goes, and whether that is a group, which decides how wide the guard is.
    ///
    /// Remembered rather than re-read out of the packet: the address sits behind an IPv6
    /// header whose parsing belongs to [`crate::mac`], and one caller already did it.
    dst: Mac,
    group: bool,
    /// Set when `packet` is a pure cumulative TCP ACK that can be superseded by a newer one.
    pure_ack: Option<PureTcpAck>,
    /// True for unicast bulk data (including small TCP tail segments of an active bulk TX
    /// stream) that must never bypass off-channel gating via `live_override`.
    bulk_data: bool,
    /// How many copies this packet was given when it was queued.
    ///
    /// Remembered rather than recomputed, because it is a decision taken at one instant
    /// about the state of the queue and read at another: a packet queued while the air
    /// was busy has one copy and must not be mistaken for a burst whose first copy has
    /// already gone.
    copies: u8,
    /// Copies still to be handed over, of that number.
    remaining: u8,
    /// The instant the next copy may start, or zero for "the next window that opens".
    ///
    /// Copies after the first are placed an availability window after the one before, so
    /// this is what keeps them apart once the first has gone.
    due_us: u64,
    /// When this packet was read out of the tunnel, or zero for "not recorded".
    ///
    /// The other end of the wait that [`Stats::tx_wait_sum_us`] measures. Zero rather
    /// than a separate flag because the clock this link runs on is monotonic from boot
    /// and never passes zero, so the two cases cannot be confused; the unit tests, which
    /// do run at zero, therefore leave the statistic alone.
    queued_us: u64,
}

/// The bridge.
pub struct Link<R: Radio, T: Tunnel> {
    radio: R,
    tunnel: T,
    node: NodeInfo,
    schedule: Schedule,
    rate_mbps: u8,
    seq: u16,
    awdl_seq: u16,
    stats: Stats,
    /// When the last PSF went out, and whether any has.
    last_presence_us: Option<u64>,
    /// When the next MIF is due, if one is scheduled.
    next_mif_us: Option<u64>,
    /// Low-duty-cycle discovery mode: announce 4/16 social slots and transmit MIFs only on
    /// active social slots until any IPv6/TCP activity promotes the link back to 16/16.
    sparse_discovery: bool,
    /// Immediate MIF override (e.g. service-state edge) that bypasses sparse slot gating once.
    mif_urgent: bool,
    /// Monotonic timestamp of the most recent inbound IPv6 packet (`rx_packets`) or outbound
    /// unicast IPv6 packet (`!dst.is_group()`). Ignores L2 presence frames (`rx_other`) and
    /// periodic unsolicited multicast announcements so Tier-1 sparse discovery actually engages.
    last_unicast_or_rx_us: u64,
    last_unicast_tx_us: u64,
    /// The node whose clock this link keeps, once one has been heard.
    ///
    /// One at a time. Adopting every sender's phase in range would put us on a
    /// superframe that no single peer is on, which is indistinguishable from being on
    /// none; the old implementation learned this the expensive way, one address per run.
    ///
    /// Not one *forever*, which is the correction: see [`PEER_SILENCE_US`]. An anchor that
    /// can never be released is an anchor held for a device that has left, and the gate
    /// keeps obeying that device's slot map while the phone in the room sends its presence
    /// frames into the floor.
    peer: Option<Mac>,
    /// 认下这个对端时，它那条 presence 帧里的 TLV 清单：`(type, length)`。
    ///
    /// 2026-11-30 真机取到的样子（iPhone，隔空投送「所有人」）：
    /// `4:73 5:21 18:41 24:40 12:47 7:9 17:14 16:40 21:2 6:11 2:24 2:67 2:34`
    /// —— Sync / Election v1 / Channel Sequence / Election v2 / HT / VHT / ARPA / Service Params
    /// 都对得上本文件里的常量，**但没有独立的 Version 或 Device Class TLV**，而 `type 2`
    /// 出现了三次。也就是说 AWDL-17 那句「版本与设备类非零才认」不是读某个固定 type 就能
    /// 满足的，得解 `type 2` 的内容。
    ///
    /// 这解释了 2026-11-30 早上那次失败：照 houji 的 `valid` 判定盲写门控，五个既有用例
    /// 当场挂掉。所以这一项**不做**——判据拿不到、收益很小（能发 presence 的设备本来都会发
    /// MIF）、风险不小（判错就是「AirDrop 开着却永远连不上」）。
    ///
    /// 2026-11-30：判「对端是不是一个真正的节点」需要 MIF 里 Version / Device Class 的
    /// 实际取值（AWDL-17），而照抄别人的常量会把「能连」变成「永远连不上」——那天试过，
    /// 五个用例当场失败。所以先只把它记下来，由 `awdld` 打一行日志，拿到真机上的真实清单
    /// 之后再决定判据。
    peer_tlvs: Option<Vec<(u8, usize)>>,

    /// When the node named by `peer` was last heard, in microseconds on the schedule's clock.
    ///
    /// Zero until one is chosen. Only meaningful while `peer` is `Some`.
    last_anchor_us: u64,
    /// When a data frame from a station was last read off the radio, whether or not the
    /// tunnel wanted it, in microseconds on the schedule's clock. Zero until one arrives.
    ///
    /// Separate from `last_anchor_us`, which is refreshed by the presence frames that carry
    /// a clock and therefore arrives every ~113 ms — far too sparse to answer "is the peer
    /// listening right now". This one is refreshed by payload, and payload is the moment a
    /// sender is by definition mid-stream and waiting for an ack. See [`PEER_LIVE_US`].
    last_data_us: u64,
    /// Whether [`Self::peer_live`] is allowed to open a window the peer's map closed.
    ///
    /// On by default, because it is the whole point of `last_data_us`. Here as a switch so
    /// the cost of *not* having it can be measured on the same link, in the same minute,
    /// against the same peer: a number compared against a baseline recorded a week earlier
    /// on a different channel is not an A/B, it is two anecdotes.
    live_override: bool,
    /// How far off the peer's boundary this node was, in TU, at the last frame.
    ///
    /// Positive means the peer's boundary is later than ours. The one number that says
    /// whether the clock is converging rather than merely being written.
    phase_err_tu: i32,
    /// The frequency the driver stamped on the last frame that carried one, in MHz.
    ///
    /// Not the channel this node announces: the channel this node's radio was *on* when a
    /// frame arrived. The two are separate because nothing in this crate tunes the radio,
    /// so on a single-radio device the second follows the station interface and can sit
    /// anywhere. A schedule built on a channel the radio is not on is a list of windows
    /// that are all closed, and the loss it produces is indistinguishable from a peer that
    /// went away — which is why it is measured rather than assumed.
    phy_mhz: Option<u16>,
    /// Whole-slot refusals since the last adoption. See [`ANCHOR_REJECT_LIMIT`].
    anchor_rejects: u8,
    /// Wrapped frames waiting for a slot phase the peer is listening in.
    queue: VecDeque<Pending>,
    /// How many copies of a small packet go out, one availability window apart.
    ///
    /// A field rather than a constant so a run can vary it without a rebuild: whether the
    /// peer's window is where the repeat assumes it is, is a question only the air
    /// answers, and the cheapest way to ask is to send more of them.
    burst: u8,
    /// When enabled, proactively send an 802.11 ADDBA Request (TID 0, win 64, Immediate BA,
    /// A-MSDU supported) to a unicast peer before streaming data so the peer opens its RX
    /// BlockAck scoreboard for hardware DP TX A-MPDUs.
    tx_addba_enabled: bool,
    tx_ba_peer: Option<Mac>,
    tx_ba_token: u8,
    tx_ba_active: bool,
    tx_ba_win: u16,
    tx_ba_last_req_us: u64,
    tx_ba_bulk_win_start_us: u64,
    tx_ba_bulk_count: u16,
    tx_ba_last_bulk_us: u64,
    /// Unicast peer actively exchanging IPv6 data with us so `listen()` re-anchors to it
    /// when multiple Apple devices are awake nearby.
    data_peer: Option<Mac>,
    data_peer_us: u64,
    /// Last time `data_peer` exchanged a bulk payload (`>= BULK_DATA_PEER_MIN_BYTES`), so
    /// small mDNS/probe packets from another awake peer (e.g. PC `nekodrop`) cannot hijack
    /// the AWDL anchor mid-transfer and thrash `peer_map` / clock synchronization.
    data_peer_bulk_us: u64,
    /// Outbound bulk TCP TX tracker: suppresses 4× duplicate storms on small established TCP
    /// tail segments once `/Upload` is streaming without weakening `/Discover` or `/Ask`.
    tx_bulk_peer: Option<Mac>,
    tx_bulk_streak: u16,
    tx_bulk_last_us: u64,
    /// Replicate outbound group-addressed IPv6 packets (`ff02::fb` mDNS, `ff02::1:ff..` NDP)
    /// into Layer-2 unicast 802.11 QoS Data frames (`Addr1 = peer_mac`) for each recently
    /// heard AWDL peer while keeping the inner IPv6 multicast header intact.
    dms: bool,
    dms_peers: Vec<(Mac, u64)>,
    /// Peers already primed for kernel `dp_tx` target learning in this session (either by
    /// an ordinary unicast TCP packet or by our 1-shot harmless IPv6/TCP RST prime).
    dms_primed: Vec<Mac>,
    /// Set when the last [`Self::flush`] hit socket TX backpressure (`WouldBlock` / `ENOBUFS`)
    /// so the event loop backs off `poll()` by at least 1 ms instead of busy-spinning at 0 ms.
    tx_backpressured: bool,
    /// Pre-allocated TX frame slab reused across `send_batch` calls to avoid 45k+/s heap allocs.
    tx_batch_bufs: Vec<Vec<u8>>,
    tx_batch_meta: Vec<(Mac, usize, u64, bool, u64)>,
    /// Zero-window parking lead in TU; 0 is off (see [`Link::set_ack_park`]).
    park_lead_tu: u8,
    /// When the last bulk data frame from the air was forwarded to the tunnel.
    rx_bulk_us: u64,
    /// The departure currently parked for, if any.
    park: Option<Park>,
    /// A peer whose predicted departures proved wrong, and until when it is not parked.
    park_distrust: Option<(Mac, u64)>,
}

impl<R: Radio, T: Tunnel> Link<R, T> {
    /// Assemble a link. `now_us` anchors the schedule, so the caller decides which clock
    /// the sequence runs on — it only has to be monotonic.
    pub fn new(radio: R, tunnel: T, node: NodeInfo, now_us: u64, rate_mbps: u8) -> Self {
        let schedule = Schedule::anchored(now_us, node.channel);
        Link {
            radio,
            tunnel,
            node,
            schedule,
            rate_mbps,
            seq: 0,
            awdl_seq: 0,
            stats: Stats::default(),
            last_presence_us: None,
            next_mif_us: None,
            sparse_discovery: false,
            mif_urgent: false,
            last_unicast_or_rx_us: 0,
            last_unicast_tx_us: 0,
            peer: None,
            peer_tlvs: None,
            last_anchor_us: 0,
            last_data_us: 0,
            live_override: true,
            phase_err_tu: 0,
            phy_mhz: None,
            anchor_rejects: 0,
            queue: VecDeque::new(),
            burst: AW_BURST,
            tx_addba_enabled: false,
            tx_ba_peer: None,
            tx_ba_token: 0,
            tx_ba_active: false,
            tx_ba_win: 0,
            tx_ba_last_req_us: 0,
            tx_ba_bulk_win_start_us: 0,
            tx_ba_bulk_count: 0,
            tx_ba_last_bulk_us: 0,
            data_peer: None,
            data_peer_us: 0,
            data_peer_bulk_us: 0,
            tx_bulk_peer: None,
            tx_bulk_streak: 0,
            tx_bulk_last_us: 0,
            dms: false,
            dms_peers: Vec::with_capacity(DMS_PEER_CAP),
            dms_primed: Vec::with_capacity(DMS_PEER_CAP),
            tx_backpressured: false,
            tx_batch_bufs: (0..128).map(|_| Vec::with_capacity(1600)).collect(),
            tx_batch_meta: Vec::with_capacity(128),
            park_lead_tu: 0,
            rx_bulk_us: 0,
            park: None,
            park_distrust: None,
        }
    }

    /// Whether the most recent [`Self::flush`] stopped due to radio TX backpressure
    /// (`WouldBlock` or `ENOBUFS`).
    pub fn tx_backpressured(&self) -> bool {
        self.tx_backpressured
    }

    /// Whether the underlying radio still holds buffered RX frames from a batched receive.
    pub fn has_buffered_rx(&self) -> bool {
        self.radio.has_buffered_rx()
    }

    /// Whether the underlying tunnel still holds segmented GSO packets in userspace.
    pub fn has_buffered_tx(&self) -> bool {
        self.tunnel.has_buffered_tx()
    }

    /// Enable or disable Layer-2 Directed Multicast (wrapping `ff02::` packets in unicast
    /// 802.11 QoS Data frames to live AWDL peers so WCN7861 AP mode does not drop them in CABQ).
    pub fn set_dms(&mut self, on: bool) {
        self.dms = on;
    }

    fn note_dms_peer(&mut self, mac: Mac, now_us: u64) {
        if mac == self.node.addr || mac.is_group() {
            return;
        }
        self.dms_peers
            .retain(|&(_, seen)| now_us.saturating_sub(seen) <= DMS_PEER_TTL_US);
        if let Some(entry) = self.dms_peers.iter_mut().find(|(m, _)| *m == mac) {
            entry.1 = now_us;
            return;
        }
        if self.dms_peers.len() >= DMS_PEER_CAP {
            if let Some((oldest_idx, _)) = self
                .dms_peers
                .iter()
                .enumerate()
                .min_by_key(|(_, &(_, seen))| seen)
            {
                self.dms_peers.swap_remove(oldest_idx);
            }
        }
        self.dms_peers.push((mac, now_us));
    }

    /// Build a minimal RFC-valid 60-byte IPv6/TCP RST packet (`fe80::self -> fe80::peer`,
    /// discard port 9 -> 9, RST flag) to prime the kernel's `opairshare_target_learn()`
    /// before the first DMS UDP/mDNS packet to a newly heard AWDL peer.
    ///
    /// Older `qca_cld3_peach_v2.ko` builds only promote a peer into `dp_tx` when they see an
    /// IPv6/TCP frame (`next_header == 6`). Without priming, DMS-unicast mDNS queries to a
    /// new or MAC-rotated iPhone fall back to the AP-mode WMI management bridge, where
    /// firmware discards ~84% of frames with `status=1`. The peer silently drops an
    /// unsolicited RST on closed port 9 per RFC 9293 §3.10.7.
    fn dms_tcp_prime_packet(src_mac: Mac, dst_mac: Mac) -> Vec<u8> {
        let src_ip = src_mac.link_local();
        let dst_ip = dst_mac.link_local();
        let mut pkt = vec![0u8; 60];
        // IPv6 header (40 bytes): version=6, payload_len=20, next_header=6 (TCP), hop_limit=255.
        pkt[0] = 0x60;
        pkt[4..6].copy_from_slice(&20u16.to_be_bytes());
        pkt[6] = 6;
        pkt[7] = 255;
        pkt[8..24].copy_from_slice(&src_ip);
        pkt[24..40].copy_from_slice(&dst_ip);
        // TCP header (20 bytes): sport=9, dport=9, data_offset=5 (20B), flags=RST (0x04).
        pkt[40..42].copy_from_slice(&9u16.to_be_bytes());
        pkt[42..44].copy_from_slice(&9u16.to_be_bytes());
        pkt[52] = 0x50;
        pkt[53] = 0x04;

        let mut sum: u32 = 0;
        let add_words = |sum: &mut u32, bytes: &[u8]| {
            for chunk in bytes.chunks_exact(2) {
                *sum += u32::from(u16::from_be_bytes([chunk[0], chunk[1]]));
            }
        };
        add_words(&mut sum, &src_ip);
        add_words(&mut sum, &dst_ip);
        sum += 20; // TCP length
        sum += 6; // Next header = TCP
        add_words(&mut sum, &pkt[40..60]);
        while (sum >> 16) != 0 {
            sum = (sum & 0xffff) + (sum >> 16);
        }
        let csum = !(sum as u16);
        pkt[56..58].copy_from_slice(&csum.to_be_bytes());
        pkt
    }

    fn note_target_primed(&mut self, mac: Mac) {
        if !self.dms_primed.contains(&mac) && self.dms_primed.len() < DMS_PEER_CAP {
            self.dms_primed.push(mac);
        }
    }

    /// Enable or disable proactive TX ADDBA Request negotiation (TID 0, win 64) for DP TX A-MPDU.
    pub fn set_tx_addba(&mut self, on: bool) {
        self.tx_addba_enabled = on;
    }

    /// Negotiated outbound TX BlockAck window size (`0` if not yet established).
    pub fn tx_ba_window(&self) -> u16 {
        if self.tx_ba_active {
            self.tx_ba_win
        } else {
            0
        }
    }

    fn maybe_send_tx_addba(&mut self, dst: Mac, pkt_len: usize, now_us: u64) {
        const ADDBA_RETRY_US: u64 = 500_000;
        const BULK_MIN_BYTES: usize = 800;
        const BULK_WINDOW_US: u64 = 100_000;
        const BULK_THRESHOLD: u16 = 6;

        if pkt_len < BULK_MIN_BYTES {
            return;
        }
        if self.tx_ba_peer != Some(dst) {
            self.tx_ba_peer = Some(dst);
            self.tx_ba_active = false;
            self.tx_ba_win = 0;
            self.tx_ba_last_req_us = 0;
            self.tx_ba_bulk_win_start_us = now_us;
            self.tx_ba_bulk_count = 0;
        }
        self.tx_ba_last_bulk_us = now_us;
        if self.tx_ba_active {
            return;
        }
        if now_us.saturating_sub(self.tx_ba_bulk_win_start_us) > BULK_WINDOW_US {
            self.tx_ba_bulk_win_start_us = now_us;
            self.tx_ba_bulk_count = 1;
            return;
        }
        self.tx_ba_bulk_count = self.tx_ba_bulk_count.saturating_add(1);
        if self.tx_ba_bulk_count < BULK_THRESHOLD {
            return;
        }
        if self.tx_ba_last_req_us != 0
            && now_us.saturating_sub(self.tx_ba_last_req_us) < ADDBA_RETRY_US
        {
            return;
        }
        self.tx_ba_token = self.tx_ba_token.wrapping_add(1).max(1);
        let ssn = self.seq;
        let frame = frame::addba_request_frame(
            self.node.addr,
            dst,
            self.seq,
            self.tx_ba_token,
            0,  // TID 0
            64, // window 64
            ssn,
            true, // A-MSDU supported
            6,    // 6 Mbps OFDM for reliable control handshake
        );
        self.seq = self.seq.wrapping_add(1);
        self.tx_ba_last_req_us = now_us;
        if self.radio.send(&frame).is_ok() {
            self.stats.tx_addba_req += 1;
            eprintln!(
                "TX_ADDBA_REQ dst={dst} token={} ssn={ssn}",
                self.tx_ba_token
            );
        }
    }

    fn maybe_end_idle_tx_ba(&mut self, now_us: u64) {
        const BA_IDLE_END_US: u64 = 2_500_000;
        if !self.tx_addba_enabled || !self.tx_ba_active || self.tx_ba_last_bulk_us == 0 {
            return;
        }
        if now_us.saturating_sub(self.tx_ba_last_bulk_us) < BA_IDLE_END_US {
            return;
        }
        if let Some(dst) = self.tx_ba_peer {
            let frame = frame::delba_frame(
                self.node.addr,
                dst,
                self.seq,
                0,    // TID 0
                true, // initiator
                39,   // QSTA_TIMEOUT
                6,    // 6 Mbps OFDM
            );
            self.seq = self.seq.wrapping_add(1);
            let _ = self.radio.send(&frame);
            eprintln!("TX_DELBA dst={dst} reason=39");
        }
        self.tx_ba_active = false;
        self.tx_ba_win = 0;
        self.tx_ba_bulk_count = 0;
    }

    fn handle_addba_response(&mut self, resp: frame::AddbaResponse) {
        if resp.dst != self.node.addr || resp.tid != 0 {
            return;
        }
        eprintln!(
            "TX_ADDBA_RESP src={} token={} status={} win={} imm={}",
            resp.src, resp.token, resp.status, resp.buffer_size, resp.immediate
        );
        if self.tx_ba_peer == Some(resp.src)
            && resp.token == self.tx_ba_token
            && resp.status == 0
            && resp.immediate
            && resp.buffer_size > 0
        {
            self.tx_ba_active = true;
            self.tx_ba_win = resp.buffer_size;
            self.stats.tx_addba_ok += 1;
        }
    }

    /// Change how many copies a small packet is repeated into.
    ///
    /// Only meaningful before the first packet is queued: what a queued packet has left
    /// is fixed at the count it was admitted with, and lowering this afterwards leaves
    /// those copies to run out on their own schedule.
    pub fn set_burst(&mut self, copies: u8) {
        self.burst = copies.clamp(1, BURST_LIMIT);
    }

    /// Close the anchor peer's TCP window shortly before it leaves the channel for long,
    /// and reopen it the moment it is back. `lead_tu` is how many TU before this node's
    /// own last ordinary transmit point ([`OFF_CHAN_LAST_TU`]) the closing starts; 0 stops
    /// parking new departures.
    ///
    /// Why. An Apple peer associated to an AP on another channel spends only part of its
    /// sequence here (a MacBook on ch 36: 7 of 16 slots on 149, away 262 or 328 ms). It
    /// sends right up to the end of its run, and this node's ACKs stop
    /// [`OFF_CHAN_LAST_TU`] into the last slot, so its whole last flight is unacknowledged
    /// when it leaves. Measured 2026-12-14, MacBook → OnePlus 15T:
    ///
    /// * Its tail-loss probe goes 10–15 ms after the last group and its RTO exactly 231 ms
    ///   later, always inside the absence. XNU recognises that RTO as spurious (timestamps)
    ///   and keeps ssthresh, but restarts cwnd at the initial window, so every run begins
    ///   with 17–59 ms of slow start.
    /// * Worse, as cwnd grows the probe slips past the departure boundary, waits out the
    ///   absence in the peer's queue and is lost; the next run is held behind the hole and
    ///   the sender takes a genuine RTO (cwnd 1, ssthresh ~11 segments). Every ~3 s, which
    ///   is what kept the average near 50–80 Mbps against ~240 Mbps inside a run.
    ///
    /// A zero window removes the trigger of both. On XNU a window shrunk to zero with data
    /// outstanding cancels the retransmit and probe timers, pulls `snd_nxt` back to
    /// `snd_una` and arms persist (first probe after 5 s), so nothing fires while the peer
    /// is away. The reopen — the original ACK again, same sequence and acknowledgement and
    /// the kernel's window — passes the window-update rule and is not a duplicate ACK; CUBIC
    /// restarts nothing after an absence this short, so the sender resumes at its cwnd.
    pub fn set_ack_park(&mut self, lead_tu: u8) {
        self.park_lead_tu = lead_tu.min(OFF_CHAN_LAST_TU);
    }

    /// How many copies a small packet is repeated into.
    pub fn burst(&self) -> u8 {
        self.burst
    }

    /// If pure ACKs to the anchor sent at `at` should carry a zero window: the departure
    /// and return instants of the absence they close for.
    fn park_departure(&self, at: u64) -> Option<(u64, u64)> {
        if self.park_lead_tu == 0
            || self.peer.is_none()
            || self.rx_bulk_us == 0
            || at.saturating_sub(self.rx_bulk_us) > PARK_RX_RECENT_US
        {
            return None;
        }
        if let Some((who, until)) = self.park_distrust {
            if self.peer == Some(who) && at < until {
                return None;
            }
        }
        let (left, away) = self.schedule.peer_departure(at)?;
        if away < PARK_MIN_ABSENCE_US {
            return None;
        }
        let cutoff = u64::from(SLOT_TU - OFF_CHAN_LAST_TU + self.park_lead_tu) * TU_US;
        (left <= cutoff).then_some((at + left, at + left + away))
    }

    /// The absence a pure ACK in `head` would be closed for if sent at `at`, after every
    /// check: the anchor, a believed long absence close enough, and room to remember the
    /// flow (a flow that could not be remembered must not be closed: nothing would reopen
    /// it). [`Link::parked_ack_open`] and [`Link::wire_packet`] both ask this, so the tail
    /// allowance and the rewrite never disagree.
    fn park_decision(&self, head: &Pending, at: u64) -> Option<(u64, u64)> {
        let ack = head.pure_ack?;
        if ack.window == 0 || head.group || self.peer != Some(head.dst) {
            return None;
        }
        let absence = self.park_departure(at)?;
        if let Some(p) = &self.park {
            if p.departs_at_us.abs_diff(absence.0) < SAME_DEPARTURE_US
                && !p.acks.iter().any(|(a, _, _)| a.same_flow(ack))
                && p.acks.len() >= PARK_FLOWS_MAX
            {
                return None;
            }
        }
        Some(absence)
    }

    /// Whether `head` is a pure ACK that may go at `at` because it is parked: such ACKs
    /// elicit no data and may run on to [`PARKED_ACK_LAST_TU`] where ordinary traffic stops
    /// at [`OFF_CHAN_LAST_TU`].
    fn parked_ack_open(&self, head: &Pending, at: u64) -> bool {
        self.schedule.owns_now(at)
            && self.slot_position_tu(at) < PARKED_ACK_LAST_TU
            && self.park_decision(head, at).is_some()
    }

    /// The bytes to put on the air for `head` at `at`: the packet itself, or a copy with a
    /// zero window plus the absence it was closed for.
    fn wire_packet<'a>(&self, head: &'a Pending, at: u64) -> (Cow<'a, [u8]>, Option<(u64, u64)>) {
        let Some(absence) = self.park_decision(head, at) else {
            return (Cow::Borrowed(&head.packet), None);
        };
        let mut copy = head.packet.clone();
        if !set_tcp_window(&mut copy, 0) {
            return (Cow::Borrowed(&head.packet), None);
        }
        (Cow::Owned(copy), Some(absence))
    }

    /// Remember a closed flow and the ACK that reopens it: the newest acknowledgement per
    /// flow, since an older one would be ignored by a sender that has seen a newer.
    fn note_parked(&mut self, ack: PureTcpAck, dst: Mac, original: Vec<u8>, absence: (u64, u64)) {
        let (departs_at_us, returns_at_us) = absence;
        self.stats.park_acks += 1;
        let fresh = match &self.park {
            Some(p) => p.departs_at_us.abs_diff(departs_at_us) >= SAME_DEPARTURE_US,
            None => true,
        };
        if fresh {
            // A park for an earlier departure that never reopened: reopen it on its own
            // schedule would now be late, so carry its flows into this one.
            let carried = self.park.take().map(|p| p.acks).unwrap_or_default();
            self.park = Some(Park {
                peer: dst,
                departs_at_us,
                returns_at_us,
                acks: carried,
                heard_back: false,
                reopen_sent: 0,
                first_reopen_us: 0,
                next_reopen_us: 0,
            });
        }
        let Some(park) = self.park.as_mut() else {
            return;
        };
        if let Some(slot) = park.acks.iter_mut().find(|(a, _, _)| a.same_flow(ack)) {
            let newer = (ack.ack_seq.wrapping_sub(slot.0.ack_seq) as i32) >= 0;
            if newer {
                *slot = (ack, dst, original);
            }
        } else if park.acks.len() < PARK_FLOWS_MAX {
            park.acks.push((ack, dst, original));
        }
    }

    /// A frame from `src` arrived. If it is the parked peer, inside the absence its map
    /// predicted, the prediction was wrong: it is still here, with a zero window and
    /// nothing to send. Reopen now, and stop parking for it for [`PARK_DISTRUST_US`].
    ///
    /// Action frames count from [`HEARD_BACK_AFTER_US`] past the predicted departure
    /// (they are not held by receive reorder); data frames only from
    /// [`HEARD_BACK_DATA_AFTER_US`], past any reorder hold that could release the end of
    /// the run into the absence. A reopen this triggers does not use up the one due at the
    /// predicted return.
    fn note_heard_for_park(&mut self, src: Mac, now_us: u64, action: bool) {
        let after = if action {
            HEARD_BACK_AFTER_US
        } else {
            HEARD_BACK_DATA_AFTER_US
        };
        let Some(park) = self.park.as_mut() else {
            return;
        };
        if park.peer != src || now_us < park.departs_at_us + after || now_us >= park.returns_at_us {
            return;
        }
        if !park.heard_back {
            park.heard_back = true;
            self.stats.park_mispredicts += 1;
        }
        self.park_distrust = Some((src, now_us + PARK_DISTRUST_US));
    }

    /// When the next reopen copy can go, if a park is waiting for one: the predicted
    /// return plus [`REOPEN_AT_TU`] (or the retry time) moved forward to the next instant
    /// the peer is believed here, or now if it was just heard; never later than the forget
    /// deadline. Never "now" while the peer is believed away, so [`Link::wake_in`] cannot
    /// spin on it.
    fn reopen_due_us(&self, now_us: u64) -> Option<u64> {
        let park = self.park.as_ref()?;
        let forget_at = park.departs_at_us + PARK_FORGET_US;
        if park.heard_back {
            return Some(park.next_reopen_us.max(now_us).min(forget_at));
        }
        let first = park.returns_at_us + u64::from(REOPEN_AT_TU) * TU_US;
        let t = first.max(park.next_reopen_us).max(now_us);
        let owned_in = self.schedule.next_owned_us(t);
        let at = if owned_in == 0 {
            let pos = self.slot_position_tu(t);
            if pos < REOPEN_AT_TU {
                t + u64::from(REOPEN_AT_TU - pos) * TU_US
            } else {
                t
            }
        } else {
            t + owned_in + u64::from(REOPEN_AT_TU) * TU_US
        };
        Some(at.min(forget_at))
    }

    /// Send the reopen ACKs of a park once the peer is back, straight to the radio and
    /// ahead of the queue, repeating until bulk data from the peer shows one was heard.
    ///
    /// They bypass the head guard on purpose: the guard protects bulk data from a peer that
    /// may still be retuning, and a 60-byte window update lost to that is simply repeated,
    /// while every TU it waits is a TU the sender sits idle.
    ///
    /// Each flow reopens with the newest pure ACK known for it — the remembered one or a
    /// newer one still queued — and queued ACKs of that flow are dropped: a sender that
    /// reopens on an older acknowledgement resends data this node already has, and a
    /// queued copy of the same one would follow as a duplicate ACK.
    fn service_reopen(&mut self, now_us: u64) {
        let Some(park) = self.park.as_ref() else {
            return;
        };
        // Bulk data from the peer after the first reopen: it was heard.
        if park.first_reopen_us != 0 && self.rx_bulk_us >= park.first_reopen_us {
            self.park = None;
            return;
        }
        let forget = now_us.saturating_sub(park.departs_at_us) > PARK_FORGET_US;
        let heard = park.heard_back;
        if !forget {
            let Some(due) = self.reopen_due_us(now_us) else {
                return;
            };
            if now_us < due {
                return;
            }
            let here = self.schedule.owns_now(now_us)
                && self.slot_position_tu(now_us) >= REOPEN_AT_TU
                && now_us >= park.returns_at_us;
            if !here && !heard {
                return;
            }
        }
        let Some(mut park) = self.park.take() else {
            return;
        };
        let mut to_send: Vec<(Mac, Vec<u8>)> = Vec::new();
        for entry in park.acks.iter_mut() {
            let flow = entry.0;
            // Newest by acknowledgement, and among equals the latest queued: a later equal
            // ACK is a window update or fresher SACK. `max_by_key` returns the last maximum.
            let newest = self
                .queue
                .iter()
                .filter_map(|e| e.pure_ack.map(|a| (a, e)))
                .filter(|(a, _)| a.same_flow(flow))
                .filter(|(a, _)| (a.ack_seq.wrapping_sub(entry.0.ack_seq) as i32) >= 0)
                .max_by_key(|(a, _)| a.ack_seq.wrapping_sub(flow.ack_seq))
                .map(|(a, e)| (a, e.dst, e.packet.clone()));
            if let Some(newer) = newest {
                *entry = newer;
            }
            // A zero window is no reopen: the kernel's buffer is full, and its own window
            // update will come through `up_step` and be sent from here. Nothing of this
            // flow is purged from the queue meanwhile.
            if entry.0.window == 0 {
                continue;
            }
            self.queue
                .retain(|e| !e.pure_ack.is_some_and(|a| a.same_flow(flow)));
            to_send.push((entry.1, entry.2.clone()));
        }
        if to_send.is_empty() {
            park.next_reopen_us = now_us + REOPEN_RETRY_US;
            if !forget {
                self.park = Some(park);
            }
            return;
        }
        for (dst, packet) in &to_send {
            let frame = frame::data_frame(
                self.node.addr,
                *dst,
                self.seq,
                self.awdl_seq,
                packet,
                self.rate_mbps,
            );
            match self.radio.send(&frame) {
                Ok(()) => {
                    self.seq = self.seq.wrapping_add(1);
                    self.awdl_seq = self.awdl_seq.wrapping_add(1);
                    self.stats.park_reopens += 1;
                    self.stats.tx_frames += 1;
                }
                Err(ref err) if is_tx_backpressure(err) => {
                    // Not sent: keep the park as it was and let the next tick retry.
                    self.tx_backpressured = true;
                    self.park = Some(park);
                    return;
                }
                Err(_) => {
                    self.seq = self.seq.wrapping_add(1);
                    self.awdl_seq = self.awdl_seq.wrapping_add(1);
                    self.stats.tx_errors += 1;
                }
            }
        }
        if park.first_reopen_us == 0 {
            park.first_reopen_us = now_us;
        }
        park.reopen_sent = park.reopen_sent.saturating_add(1);
        park.heard_back = false;
        park.next_reopen_us = now_us
            + if park.reopen_sent < REOPEN_FAST {
                REOPEN_RETRY_US
            } else {
                REOPEN_SLOW_RETRY_US
            };
        if !forget {
            self.park = Some(park);
        }
    }

    /// Turn the freshly-heard-payload override off, to measure what it is worth.
    ///
    /// Off restores the old rule exactly — a frame may start only in a slot the peer's own
    /// map gives this node — so the two runs differ in nothing but this bit.
    pub fn set_live_override(&mut self, on: bool) {
        self.live_override = on;
    }

    /// The schedule, for a status line.
    pub fn schedule(&self) -> &Schedule {
        &self.schedule
    }

    /// The totals so far.
    pub fn stats(&self) -> Stats {
        self.stats
    }

    /// 时钟源那个 peer 最近一次 presence 帧的时刻（微秒，调度时钟）。
    ///
    /// <p>这是整个工程里**唯一能直接回答「对端此刻还在不在 AWDL 链路上」的信号**：mDNS 应答会
    /// 休眠、8770 会拒连、RST 只能说明它在，而 PSF presence 是它在链路上真实存在的行为本身。
    /// 2026-11-27 的判据调整（用户要求：打开 AirDrop 很快出现、关掉很快清除、放着不消失）就建立
    /// 在它上面——用它的年龄，而不是数 mDNS 沉默了多少秒。
    ///
    /// <p>返回原始时刻而不是年龄，是因为年龄要一个“现在”，而这条链路上的“现在”由调用方
    /// （`awdld` 的拍子）持有；在这里自己取时钟会和拍子差半个周期。
    pub fn last_presence_us(&self) -> Option<u64> {
        self.peer?;
        (self.last_anchor_us != 0).then_some(self.last_anchor_us)
    }

    /// The node this link announces itself as.
    pub fn node(&self) -> &NodeInfo {
        &self.node
    }

    /// Updates `TLV_SERVICE_PARAMS` state, increments non-zero `sui` on EVERY transition
    /// (both `on` and `off`), and immediately arms PSF + MIF so nearby Apple peers refresh
    /// their Bonjour cache within one slot without ever seeing an all-zero `sui = 0`.
    pub fn set_service_state(&mut self, active: bool, now_us: u64) -> (bool, u16) {
        self.node.service_params_on = active;
        let next = self.node.service_update_index.wrapping_add(1);
        self.node.service_update_index = if next == 0 { 1 } else { next };
        self.last_presence_us = None;
        self.next_mif_us = Some(now_us);
        self.mif_urgent = true;
        (active, self.node.service_update_index)
    }

    /// Build the 4/16 Apple-aligned social-slot channel map (`slots 0, 2, 8, 10`) used during
    /// low-duty-cycle discovery so non-social slots can yield airtime to STA Wi-Fi while
    /// preserving 100% overlap with Apple's 5 GHz discovery slots (`2` and `10`, e.g.
    /// `[6, 0, 149, 0, ..., 6, 0, 149, 0, ...]`).
    pub fn sparse_slots(channel: u8) -> [u8; SLOTS] {
        let mut slots = [0u8; SLOTS];
        slots[0] = channel;
        slots[2] = channel;
        slots[8] = channel;
        slots[10] = channel;
        slots
    }

    /// Build the sparse announced slot map, guaranteeing at least one overlapping slot with the
    /// currently believed peer map so `owns_now()` and MIFs can never deadlock to 0/16 overlap
    /// even if a peer uses non-standard 5 GHz social slots.
    fn sparse_slots_for_peer(&self, channel: u8) -> [u8; SLOTS] {
        let mut slots = Self::sparse_slots(channel);
        if let Some(peer) = self.schedule.peer_map() {
            let has_overlap = slots
                .iter()
                .zip(peer.iter())
                .any(|(&own, &p)| own == channel && p == channel);
            if !has_overlap {
                for (own, &p) in slots.iter_mut().zip(peer.iter()) {
                    if p == channel {
                        *own = channel;
                    }
                }
            }
        }
        slots
    }

    /// Toggle Tier-1 sparse discovery (`4/16` social slots + active-slot MIF cadence) vs
    /// Tier-2 full-slot mode (`16/16`). Returns `true` when the mode actually changed.
    pub fn set_sparse_discovery(&mut self, sparse: bool, now_us: u64) -> bool {
        if self.sparse_discovery == sparse {
            return false;
        }
        self.sparse_discovery = sparse;
        let ch = self.schedule.channel();
        if sparse {
            let slots = self.sparse_slots_for_peer(ch);
            self.schedule.announce(slots);
        } else {
            self.schedule.announce([ch; SLOTS]);
            self.last_presence_us = None;
            self.next_mif_us = Some(now_us);
            self.mif_urgent = true;
        }
        true
    }

    /// Whether the link is currently in Tier-1 sparse discovery mode.
    pub fn is_sparse_discovery(&self) -> bool {
        self.sparse_discovery
    }

    /// Timestamp (µs) of the latest inbound IPv6 packet or outbound unicast IPv6 packet.
    pub fn last_unicast_or_rx_us(&self) -> u64 {
        self.last_unicast_or_rx_us
    }

    /// Latest outbound unicast, excluding multicast discovery and unrelated inbound packets.
    pub fn last_unicast_tx_us(&self) -> u64 {
        self.last_unicast_tx_us
    }

    /// Consume the link and return its underlying `(radio, tunnel)` so callers can keep
    /// `awdltun0` persistent across kernel hot-suspend/resume cycles.
    pub fn into_parts(self) -> (R, T) {
        (self.radio, self.tunnel)
    }

    /// The radio, for a caller that has to poll its descriptor alongside the tunnel's.
    pub fn radio(&self) -> &R {
        &self.radio
    }

    /// The tunnel, likewise.
    pub fn tunnel(&self) -> &T {
        &self.tunnel
    }

    /// Wrap one packet from the tunnel and queue it for its slot phase.
    ///
    /// The destination address comes from the packet's own IPv6 header: a unicast
    /// link-local address carries a modified EUI-64, and a multicast group maps onto
    /// `33:33`. A packet whose destination implies no MAC — a privacy address, or a
    /// global one — is dropped, because the AWDL link carries neither.
    ///
    /// Nothing is transmitted here. See [`Link::flush`] for why.
    ///
    /// `now_us` is the instant the packet was read, on the schedule's clock. It is the
    /// other end of the wait the status line reports, and it is taken here rather than
    /// inside because the caller has already read the clock for the drain — see the
    /// matching argument on [`Link::down`].
    /// Wrap one packet from the tunnel and queue it for its slot phase, distinguishing
    /// "queued", "read and discarded", and "tunnel empty".
    pub fn up_step(&mut self, buf: &mut [u8], now_us: u64) -> io::Result<Step> {
        let Some(len) = self.tunnel.recv(buf)? else {
            return Ok(Step::Empty);
        };
        let packet = &buf[..len];
        if packet.len() < 40 || packet[0] >> 4 != 6 {
            // The tunnel is configured for IPv6 only; anything else is a routing mistake
            // above this layer and there is no frame to build for it.
            return Ok(Step::Discarded);
        }
        let mut dst_addr = [0u8; 16];
        dst_addr.copy_from_slice(&packet[24..40]);
        let Some(dst) = Mac::for_ipv6(&dst_addr) else {
            return Ok(Step::Discarded);
        };
        let pure_ack = PureTcpAck::parse(packet);
        if let (Some(newer), Some(park)) = (pure_ack, self.park.as_mut()) {
            // Keep the reopen current: the newest acknowledgement of a parked flow is the
            // one to reopen with, even if this ACK itself leaves through the queue.
            // An equal acknowledgement read later is newer too: it is how the kernel
            // announces a window that opened, or carries fresher SACK blocks.
            if let Some(slot) = park.acks.iter_mut().find(|(a, _, _)| a.same_flow(newer)) {
                if (newer.ack_seq.wrapping_sub(slot.0.ack_seq) as i32) >= 0 {
                    *slot = (newer, dst, packet.to_vec());
                }
            }
        }
        if let Some(newer) = pure_ack {
            // 1. Plain cumulative ACK supersedes older ACKs on the same flow (including
            //    remaining +16/+32/+48 ms burst copies).
            // 2. SACK ACK never drops an unsent first copy of another SACK ACK, but DOES
            //    evict already-sent repeat copies (`remaining < copies`) on the same flow
            //    so a loss event cannot amplify 4x and overflow the 64-slot WMI TX ring.
            self.queue.retain(|entry| {
                let Some(older) = entry.pure_ack else {
                    return true;
                };
                if newer.supersedes(older) {
                    return false;
                }
                if newer.has_sack && newer.same_flow(older) && entry.remaining < entry.copies {
                    return false;
                }
                true
            });
        }
        if self.queue.len() >= QUEUE_LIMIT {
            // Counted, not silently dropped: a queue that is full while `flush` is running
            // means the window is narrower than the offered load, and the number is the
            // only way to tell that apart from a peer that stopped answering.
            self.stats.tx_dropped += 1;
            return Ok(Step::Forwarded);
        }

        if !dst.is_group() {
            self.last_unicast_or_rx_us = now_us;
            self.last_unicast_tx_us = now_us;
        }
        let tcp_data = !dst.is_group() && is_established_tcp_data(packet);
        if tcp_data && packet.len() > BURST_MAX {
            self.note_tx_bulk(dst, now_us);
        }
        let tx_bulk_small =
            tcp_data && packet.len() <= BURST_MAX && self.is_tx_bulk_active(dst, now_us);
        let bulk_data =
            !dst.is_group() && pure_ack.is_none() && (packet.len() > BURST_MAX || tx_bulk_small);

        let copies = if pure_ack.is_some_and(|a| a.has_sack) {
            if self.queue.is_empty() {
                self.burst.min(2)
            } else {
                1
            }
        } else if tx_bulk_small {
            1
        } else {
            self.copies_now(packet)
        };
        if dst.is_group() && self.dms {
            self.dms_peers
                .retain(|&(_, seen)| now_us.saturating_sub(seen) <= DMS_PEER_TTL_US);
            if !self.dms_peers.is_empty() {
                let peers: Vec<Mac> = self.dms_peers.iter().map(|&(m, _)| m).collect();
                for peer_mac in peers {
                    if !self.dms_primed.contains(&peer_mac) && self.dms_primed.len() < DMS_PEER_CAP
                    {
                        if self.queue.len() >= QUEUE_LIMIT {
                            self.stats.tx_dropped += 1;
                            break;
                        }
                        self.dms_primed.push(peer_mac);
                        self.queue.push_back(Pending {
                            packet: Self::dms_tcp_prime_packet(self.node.addr, peer_mac),
                            dst: peer_mac,
                            group: false,
                            pure_ack: None,
                            bulk_data: false,
                            copies: 1,
                            remaining: 1,
                            due_us: 0,
                            queued_us: now_us,
                        });
                    }
                    if self.queue.len() >= QUEUE_LIMIT {
                        self.stats.tx_dropped += 1;
                        break;
                    }
                    self.queue.push_back(Pending {
                        packet: packet.to_vec(),
                        dst: peer_mac,
                        group: false,
                        pure_ack: None,
                        bulk_data: false,
                        copies,
                        remaining: copies,
                        due_us: 0,
                        queued_us: now_us,
                    });
                }
                return Ok(Step::Forwarded);
            }
        }
        if !dst.is_group() && packet[6] == 6 {
            self.note_target_primed(dst);
        }
        self.queue.push_back(Pending {
            packet: packet.to_vec(),
            dst,
            group: dst.is_group(),
            pure_ack,
            bulk_data,
            copies,
            remaining: copies,
            due_us: 0,
            queued_us: now_us,
        });
        Ok(Step::Forwarded)
    }

    /// Convenience wrapper over [`Link::up_step`] returning `true` when a packet was queued.
    pub fn up(&mut self, buf: &mut [u8], now_us: u64) -> io::Result<bool> {
        Ok(matches!(self.up_step(buf, now_us)?, Step::Forwarded))
    }

    /// How many copies this packet is worth, given what is already waiting.
    ///
    /// The repetition across a slot is bought with airtime on the one channel the peer is
    /// also using, and it is worth that air only while there is some to spare. The four
    /// copies were measured on handshake traffic, which is sparse and small. A TCP stream
    /// is neither: a 162 MB transfer offers about 280 acknowledgements a second, every one
    /// of them under [`BURST_MAX`], so four copies each is a thousand frames a second
    /// aimed at a window that releases [`WINDOW_FRAMES`] of them. Measured on the phone
    /// 2026-11-15: `tx=13318p/53017f` against `drop=164899` — ninety-two per cent of
    /// everything the tunnel offered was dropped for want of queue space, and what got
    /// dropped was chosen by arrival order, so the SYN-ACK and the reply that ends a
    /// transfer queued behind sixty-four acknowledgements and were discarded with them.
    /// The peer then waited an RTO it did not have to wait, and the transfer that had
    /// already finished on this side stayed "正在发送" on the other.
    ///
    /// So the copies are spent only when nothing is waiting. A queue already holding a
    /// window's worth says the airtime is spoken for, and one copy is the honest number
    /// there: a lost acknowledgement costs a retransmit the peer was going to make
    /// anyway, while a dropped SYN-ACK costs a round trip on a link whose timer is
    /// seconds long.
    fn copies_now(&self, packet: &[u8]) -> u8 {
        if self.queue.len() >= WINDOW_FRAMES {
            return 1;
        }
        // **纯 TCP ACK 只发一份。**
        //
        // 2026-11-30 真机数据：接收 iPhone 发来的大文件时只有 0.5 MB/s，而同一台 iPhone
        // 发给 Windows 上的 nekodrop 是 20~35 MB/s。速率折算成「每秒 500 包」，正好是
        // cwnd 卡在初始 10 段的样子（10 × 1386 B ÷ 一次往返）。
        //
        // 让 cwnd 一直长不起来的机制就在这里：我们给每个 ACK 发 4 份（`copies_for` 对任何
        // ≤`BURST_MAX` 的包都给 `burst` 份），对端接连收到同样的 ACK，就会把重复当成丢包
        // 信号、触发快速重传并把 cwnd 减半——刚涨起来又被打回去。而改成 1 份时又因为丢
        // ACK 直接断流（同一天实测两次失败），所以答案不是「多」也不是「少」，是**分类**。
        //
        // SYN/FIN/RST 仍然多副本：握手那几帧丢了要等秒级的 RTO，重复它们也没有「重复 ACK」
        // 的歧义（对端按序号去重）。
        // 2026-11-30 实测：**不能降到 1**。降到 1 时传输在 7.8 MiB 处
        // `Software caused connection abort` —— AWDL 没有链路层重传，丢一个 ACK 就是对方
        // 等 RTO，等够就放弃。所以「重复 ACK 让 cwnd 减半」那条推断是错的，副本是保命的，
        // 不是浪费。真正要查的是**延迟**（平均排队 3~13 ms），不是数量。
        copies_for(packet.len(), self.burst)
    }

    /// How long before a queued frame may go out: zero when one may go now.
    ///
    /// Zero with an empty queue too, because for this question "nothing is waiting" and
    /// "wait no longer" are the same number. **That is exactly why this is not the function
    /// a sleeping loop should call**: the loop needs the earlier of this and the presence
    /// timer, and a `min` would read the empty-queue zero as "wake immediately". Ask
    /// [`wake_in`] instead — it is the same two timers with the empty queue resolved.
    ///
    /// [`wake_in`]: Self::wake_in
    pub fn send_due_in(&self, now_us: u64) -> u64 {
        let Some(head) = self.queue.front() else {
            return 0;
        };
        if head.due_us > now_us {
            // A later copy of something already going out. Its own spacing is the whole
            // answer, and it was placed inside a window when it was scheduled.
            return head.due_us - now_us;
        }
        if self.window_open_for(now_us, head.group, head.bulk_data) {
            return 0;
        }
        let has_map = self.schedule.has_peer_map();
        let guard = if !head.group && has_map && !self.schedule.peer_same_prev(now_us) {
            OFF_CHAN_START_TU
        } else {
            guard_tu(head.group)
        };
        let next_guard = if head.group {
            MULTICAST_GUARD_TU
        } else if has_map {
            OFF_CHAN_START_TU
        } else {
            UNICAST_GUARD_TU
        };
        let owned = self.schedule.next_owned_us(now_us);
        if owned == 0 && self.schedule.owns_now(now_us) {
            // We are inside an owned slot, blocked only by its head or tail guard.
            // If blocked by the head guard (pos < guard), wait only the remaining 1..guard
            // TU inside *this* slot — never sleep a full extra 65.5 ms slot!
            let pos = self.slot_position_tu(now_us);
            if pos < guard {
                let elapsed_in_slot =
                    crate::schedule::SLOT_US.saturating_sub(self.schedule.next_slot_us(now_us));
                let guard_us = u64::from(guard) * TU_US;
                return guard_us.saturating_sub(elapsed_in_slot);
            }
            // Blocked by the tail guard: jump to the next usable slot after the current one,
            // plus its head guard (OFF_CHAN_START_TU when returning from an off-channel slot).
            let to_next_owned = self.schedule.next_owned_after_current_us(now_us);
            return to_next_owned + u64::from(next_guard) * TU_US;
        }
        let to_slot = if owned == 0 {
            self.schedule.next_slot_us(now_us)
        } else {
            owned
        };
        to_slot + u64::from(next_guard) * TU_US
    }

    /// Release whatever the slot phase allows, oldest first; returns how many frames.
    ///
    /// A peer is in its receive window for part of a slot, not all of it, and a frame that
    /// starts outside it is not heard — it is not acked either, so the loss is discovered
    /// a slot later. That is why data goes through here rather than straight from
    /// [`Link::up`]: the tunnel path has no idea what phase of the slot it is in, and the
    /// kernel writes whenever it has a segment ready.
    ///
    /// A packet is released once per call at most when it is small, because its remaining
    /// copies are [placed an availability window apart](AW_BURST) and are therefore not due
    /// yet. A large packet has one copy and bursts up to [`WINDOW_FRAMES`] into a single
    /// window, advancing the clock by each frame's own airtime rather than waiting for the
    /// next boundary: a frame that starts inside the window is worth more than the tick
    /// spent waiting for the boundary behind it.
    ///
    /// **The first copy of a packet is never held for the sake of the rest.** Three variants
    /// of this were built and measured, and the least clever won:
    ///
    /// | what `flush` did with a burst that did not fit | ping | average RTT |
    /// | --- | --- | --- |
    /// | sent the first copy now, copies behind it waited their turn | **12/20** | **88 ms** |
    /// | held the packet for a window this node owns with room for all four | 10/20 | 175 ms |
    /// | sent only the copies that still fitted | 9/20 | 244 ms |
    ///
    /// The reason waiting loses is the shape of the peer's own map, read off the air rather
    /// than inferred. A phone announces sixteen slots in two alternating shapes, and the
    /// channel this node happens to sit on is not always the crowded one:
    ///
    /// ```text
    /// 44 44 149  0  0  0  0 44  6 44 149 44  0  0  0 44    six on 44, two on 149
    /// 44  0 149  0  0  0  0  0  6  0 149  0  0  0  0  0    one on 44, two on 149
    /// ```
    ///
    /// A copy that waits for the next slot this node owns may therefore wait for a slot the
    /// peer is on some other channel for — the wait is paid in full and buys nothing. The
    /// first copy costs one availability window and can be heard in the slot that is open
    /// right now; the three behind it are cheap to lose and expensive to delay. Cutting the
    /// burst short is worse still: it gives up the repetition that turned 1/20 into 12/20.
    ///
    /// The other half of this is that the channel matters more than the slot. Same binary,
    /// same phone, only `--channel` changed: 149 gave 7/20 at 491 ms, 44 gave 15/20 at
    /// 410 ms with a 6.5 ms minimum and 46 packets received against 8.
    pub fn flush(&mut self, now_us: u64) -> usize {
        self.tx_backpressured = false;
        if self.peer.is_some() && now_us.saturating_sub(self.last_anchor_us) > PEER_SILENCE_US {
            // Release a departed anchor even if no new action frames are arriving to trigger
            // `listen()`. Otherwise a dead neighbour's 2/16-slot ch-44 map stays latched
            // forever whenever monitor action RX pauses, throttling transfers on ch 149.
            self.peer = None;
            self.schedule.forget_peer();
            self.node.reset_master();
            self.anchor_rejects = 0;
            self.stats.anchor_released += 1;
        }
        self.maybe_end_idle_tx_ba(now_us);
        self.service_reopen(now_us);
        let mut frames = 0;
        let mut at = now_us;
        // How many heads in a row have been stepped over while looking for one that may go.
        //
        // A packet small enough to be repeated is released once per availability window, so
        // most of the time the head is a copy that is not due for another sixteen
        // milliseconds. Stopping there is what this used to do, and it stopped the whole
        // queue with it: `send_due_in` reads the head too, so the loop slept for that
        // window while ready packets sat behind it. The cost is not the airtime, it is the
        // round trip — the peer measures its own against when the acknowledgement for a
        // segment comes back, and 48 ms of queueing (four copies, one window apart) is a
        // round trip it cannot grow a window over. Measured 2026-11-15 on a 45 MB photo
        // transfer: `tx=23171p/76575f` in 5 s, i.e. 386 frames and 96 packets a second at a
        // round trip the phone read as one slot, and `rx` that never passed 200 KB/s.
        //
        // Bounded by the queue length: a queue in which nothing is due has no head worth
        // looking for, and walking it forever would be a spinner.
        let mut passed = 0usize;
        const SEND_BATCH_MAX: usize = 128;
        while frames < WINDOW_FRAMES {
            let (due_us, group, bulk_data, copies, remaining, queued_us) = match self.queue.front()
            {
                Some(head) => (
                    head.due_us,
                    head.group,
                    head.bulk_data,
                    head.copies,
                    head.remaining,
                    head.queued_us,
                ),
                None => break,
            };
            let parked_open = self
                .queue
                .front()
                .is_some_and(|head| self.parked_ack_open(head, at));
            if !self.window_open_for(at, group, bulk_data) && !parked_open {
                if passed >= self.queue.len() {
                    break;
                }
                self.queue.rotate_left(1);
                passed += 1;
                continue;
            }
            if due_us > at {
                if passed >= self.queue.len() {
                    break;
                }
                self.queue.rotate_left(1);
                passed += 1;
                continue;
            }

            // Batch consecutive single-copy due frames (bulk TCP data & pure ACKs) into one
            // `sendmmsg` call using the pre-allocated slab so steady-state TX avoids both
            // 45k+/s syscalls and 45k+/s heap allocations.
            if copies == 1 && remaining == 1 && !self.tx_addba_enabled {
                let cap = (WINDOW_FRAMES - frames)
                    .min(SEND_BATCH_MAX)
                    .min(self.tx_batch_bufs.len());
                self.tx_batch_meta.clear();
                // Only parked frames are listed, by batch index: with nothing parked this
                // never allocates.
                let mut batch_park: Vec<BatchPark> = Vec::new();
                let mut batch_len = 0usize;
                let mut sim_at = at;
                let mut sim_seq = self.seq;
                let mut sim_awdl = self.awdl_seq;

                for head in self.queue.iter().take(cap) {
                    if head.copies != 1 || head.remaining != 1 || head.due_us > sim_at {
                        break;
                    }
                    if !self.window_open_for(sim_at, head.group, head.bulk_data)
                        && !self.parked_ack_open(head, sim_at)
                    {
                        break;
                    }
                    let h_live = !self.schedule.owns_now(sim_at);
                    let (wire, parked) = self.wire_packet(head, sim_at);
                    frame::data_frame_into(
                        &mut self.tx_batch_bufs[batch_len],
                        self.node.addr,
                        head.dst,
                        sim_seq,
                        sim_awdl,
                        &wire,
                        self.rate_mbps,
                    );
                    if let (Some(absence), Some(ack)) = (parked, head.pure_ack) {
                        batch_park.push((batch_len, ack, head.packet.clone(), absence));
                    }
                    let frame_len = self.tx_batch_bufs[batch_len].len();
                    batch_len += 1;
                    self.tx_batch_meta.push((
                        head.dst,
                        head.packet.len(),
                        head.queued_us,
                        h_live,
                        sim_at,
                    ));
                    sim_seq = sim_seq.wrapping_add(1);
                    sim_awdl = sim_awdl.wrapping_add(1);
                    let pace_us = if self.node.he80 {
                        if self.schedule.has_peer_map()
                            && !self.schedule.peer_same_next(sim_at)
                            && self.slot_position_tu(sim_at) >= OFF_CHAN_LAST_TU.saturating_sub(4)
                        {
                            (frame_len as u64 * 8) / 400 + 8
                        } else {
                            (frame_len as u64 * 8) / 1100 + 2
                        }
                    } else {
                        Self::air_time_us(self.rate_mbps, frame_len)
                    };
                    sim_at += pace_us;
                }

                if batch_len > 0 {
                    let want = batch_len;
                    match self.radio.send_batch(&self.tx_batch_bufs[..batch_len]) {
                        Ok(sent) => {
                            for i in 0..sent {
                                let (dst, pkt_len, q_us, h_live, send_at) = self.tx_batch_meta[i];
                                let _ = self.queue.pop_front();
                                if let Some(at_i) = batch_park.iter().position(|e| e.0 == i) {
                                    let (_, ack, original, absence) = batch_park.swap_remove(at_i);
                                    self.note_parked(ack, dst, original, absence);
                                }
                                if !dst.is_group() {
                                    self.note_data_peer(dst, pkt_len, send_at);
                                }
                                self.seq = self.seq.wrapping_add(1);
                                self.awdl_seq = self.awdl_seq.wrapping_add(1);
                                frames += 1;
                                passed = 0;
                                self.stats.tx_packets += 1;
                                self.stats.tx_bytes += pkt_len as u64;
                                if h_live {
                                    self.stats.tx_live += 1;
                                }
                                if q_us != 0 {
                                    self.stats.record_wait(send_at.saturating_sub(q_us));
                                }
                                self.stats.tx_frames += 1;
                                let flen = self.tx_batch_bufs[i].len();
                                at = send_at
                                    + if self.node.he80 {
                                        if self.schedule.has_peer_map()
                                            && !self.schedule.peer_same_next(send_at)
                                            && self.slot_position_tu(send_at)
                                                >= OFF_CHAN_LAST_TU.saturating_sub(4)
                                        {
                                            (flen as u64 * 8) / 400 + 8
                                        } else {
                                            (flen as u64 * 8) / 1100 + 2
                                        }
                                    } else {
                                        Self::air_time_us(self.rate_mbps, flen)
                                    };
                            }
                            if sent < want {
                                self.tx_backpressured = true;
                                break;
                            }
                            continue;
                        }
                        Err(ref err) if is_tx_backpressure(err) => {
                            self.tx_backpressured = true;
                            break;
                        }
                        Err(_) => {
                            self.stats.tx_errors += 1;
                            self.seq = self.seq.wrapping_add(1);
                            self.awdl_seq = self.awdl_seq.wrapping_add(1);
                            self.queue.pop_front();
                            continue;
                        }
                    }
                }
            }

            // Which of the two conditions opened it, asked once here and spent below.
            //
            // The counter is advanced only for a packet that actually leaves, and only on
            // its first copy, so it is read the same way `tx_packets` is: "of the packets
            // sent, how many went out because the peer had just spoken". Counting the
            // check instead — which is what this did at first — also counts the two cases
            // that follow: the head that is not due yet and gets rotated past, and the
            // copies after the first. On a transfer that was 144 759 against 3 865
            // packets, a number 37 times the traffic it described.
            let live = !self.schedule.owns_now(at);
            // Read out of the head before taking it mutably: `window_open` and the frame
            // builder both want a borrow of `self`, and the queue entry cannot hold one
            // across them.
            //
            // First of its copies, which is when the packet counts as sent rather than the
            // last, so a counter read between two copies still says the packet left.
            let first = remaining == copies;
            let (dst, pkt_len) = match self.queue.front() {
                Some(head) => (head.dst, head.packet.len()),
                None => break,
            };
            if !dst.is_group() {
                self.note_data_peer(dst, pkt_len, at);
                if self.tx_addba_enabled {
                    self.maybe_send_tx_addba(dst, pkt_len, at);
                }
            }
            let (frame, parked) = {
                let Some(head) = self.queue.front() else {
                    break;
                };
                let (wire, parked) = self.wire_packet(head, at);
                let frame = frame::data_frame(
                    self.node.addr,
                    head.dst,
                    self.seq,
                    self.awdl_seq,
                    &wire,
                    self.rate_mbps,
                );
                let parked = parked.and_then(|absence| {
                    head.pure_ack
                        .map(|ack| (ack, head.dst, head.packet.clone(), absence))
                });
                (frame, parked)
            };
            let Some(head) = self.queue.front_mut() else {
                break;
            };
            self.seq = self.seq.wrapping_add(1);
            self.awdl_seq = self.awdl_seq.wrapping_add(1);

            match self.radio.send(&frame) {
                Ok(()) => {
                    frames += 1;
                    passed = 0;
                    if first {
                        self.stats.tx_packets += 1;
                        self.stats.tx_bytes += head.packet.len() as u64;
                        if live {
                            self.stats.tx_live += 1;
                        }
                        // The wait this node imposed on the peer, closed here because
                        // this is the first instant any of the packet could be heard.
                        if queued_us != 0 {
                            self.stats.record_wait(at.saturating_sub(queued_us));
                        }
                    }
                    self.stats.tx_frames += 1;
                    let start = at;
                    at += if self.node.he80 {
                        (frame.len() as u64 * 8) / 1100 + 2
                    } else {
                        Self::air_time_us(self.rate_mbps, frame.len())
                    };
                    head.remaining -= 1;
                    if head.remaining == 0 {
                        self.queue.pop_front();
                    } else {
                        // The next copy goes into the next availability window, which is
                        // the one a peer that missed this one may be listening in. Placed
                        // from the instant this frame *started*, so the spacing is the AW
                        // and not the AW plus however long this frame held the air.
                        head.due_us = start + u64::from(AW_PERIOD_TU) * TU_US;
                        // And out of the head, for the reason `passed` gives above: this
                        // packet now has sixteen milliseconds to wait, and the packets
                        // behind it have none. Order is not owed to anyone here — a copy of
                        // a frame already handed over carries the same sequence number as
                        // its predecessor, and the IPv6 packets underneath are reassembled
                        // by the peer's own stack.
                        self.queue.rotate_left(1);
                    }
                    if let Some((ack, dst, original, absence)) = parked {
                        self.note_parked(ack, dst, original, absence);
                    }
                }
                Err(ref err) if is_tx_backpressure(err) => {
                    // Socket send buffer / qdisc is temporarily full: leave the packet at the
                    // head of the queue to retry on the next tick instead of creating a silent
                    // burst loss that halves TCP cwnd.
                    self.seq = self.seq.wrapping_sub(1);
                    self.awdl_seq = self.awdl_seq.wrapping_sub(1);
                    self.tx_backpressured = true;
                    break;
                }
                Err(_) => {
                    self.stats.tx_errors += 1;
                    // The frame was refused rather than heard, so the copy is spent either
                    // way; dropping it is what keeps a broken descriptor from spinning.
                    self.queue.pop_front();
                }
            }
        }
        frames
    }

    /// Whether this instant sits inside the part of a slot a frame may start in.
    ///
    /// Two conditions, and the second one is not a refinement of the first: the slot has
    /// to exist on this channel before it matters how far into it the clock is. A slot the
    /// peer spends elsewhere is a slot in which its receiver is elsewhere, and four copies
    /// inside it share that one slot's fate.
    ///
    /// **Unless the peer has just spoken to us.** The map is a forecast and payload is a
    /// reading; when a data frame has arrived within [`PEER_LIVE_US`] the forecast has been
    /// overtaken by an event, and the gate opens. That is the whole of the fix for the waits
    /// [`PEER_LIVE_US`] documents: the acks this node owes the peer are the packets the
    /// peer is blocked on, and they were the ones being held for up to half a sequence
    /// because the believed map named two slots of sixteen on this channel while the phone
    /// was in fact here, sending.
    ///
    /// The slot-position test is kept for that case, not dropped with the map test, because
    /// it answers a different question: a frame that starts before the guard lands while the
    /// peer is still closing out the previous slot, and one that starts after
    /// [`WINDOW_LAST_TU`] runs past the boundary. Neither is about which channel anybody is
    /// on.
    #[cfg(test)]
    fn window_open(&self, now_us: u64, group: bool) -> bool {
        self.window_open_for(now_us, group, false)
    }

    /// Whether the peer is currently expected to be listening on our channel for unicast
    /// control/data (used by the daemon to avoid kicking FW ADDBA into off-channel slots).
    pub fn peer_window_open(&self, now_us: u64) -> bool {
        self.window_open_for(now_us, false, false)
    }

    fn window_open_for(&self, now_us: u64, group: bool, bulk_data: bool) -> bool {
        let pos = self.slot_position_tu(now_us);
        if self.schedule.owns_now(now_us) {
            // Unicast traffic only needs a start guard when the peer may have just switched
            // from another channel, and an end guard when the peer is about to switch away
            // (same rule as nekodrop/awdl_policy.h and houji-airdrop/owly-awdl). Skipping
            // interior guards across contiguous same-channel slots eliminates the 11.3 ms
            // blackout every 65.5 ms during sustained transfers.
            let has_map = self.schedule.has_peer_map();
            let need_start_guard = group || !self.schedule.peer_same_prev(now_us);
            let need_end_guard = group || !self.schedule.peer_same_next(now_us);
            let start_tu = if group {
                MULTICAST_GUARD_TU
            } else if has_map {
                OFF_CHAN_START_TU
            } else {
                UNICAST_GUARD_TU
            };
            // Only bulk TX data holds a deep hardware TQM queue (17-24 ms) needing the wider
            // `OFF_CHAN_LAST_TU` drain guard before ch 6. Pure TCP ACKs and small control frames
            // transmit immediately (<0.1 ms), so keeping `WINDOW_LAST_TU` avoids an extra 16 ms
            // ACK blackout before ch 6 that otherwise drops RX throughput by ~8 MB/s.
            let end_tu = if group {
                WINDOW_LAST_TU
            } else if has_map && bulk_data {
                OFF_CHAN_LAST_TU
            } else {
                WINDOW_LAST_TU
            };
            if (!need_start_guard || pos >= start_tu) && (!need_end_guard || pos < end_tu) {
                return true;
            }
            // Never override the tail guard right before an off-channel slot: hardware TQM
            // needs those 16 TU to absorb ±10 TU clock skew + drain queued A-MSDUs before
            // the peer tunes away (e.g. ch 6), preventing periodic 4/s TCP drops.
            if need_end_guard && pos >= end_tu {
                return false;
            }
            // Start guard only: if the peer already sent payload inside this slot, reply now.
            return !group
                && self.live_override
                && self.peer_live(now_us)
                && self.schedule.slot_index(self.last_data_us) == self.schedule.slot_index(now_us);
        }
        if !self.live_override || !self.peer_live(now_us) {
            return false;
        }
        // Never blast bulk TCP data into an explicit off-channel slot (e.g. ch 6 or ch 36 on
        // a 7/16 cross-channel MacBook map), or into any unowned slot when the peer already
        // gives us >= 8/16 slots. Reserve unowned-slot live_override for pure ACKs / small
        // control frames, or for `ch = 0` idle/unassigned slots in a stale sparse map.
        let explicit_other_ch = matches!(
            self.schedule.peer_slot_channel(now_us),
            Some(ch) if ch != 0 && ch != self.schedule.channel()
        );
        if bulk_data && (self.schedule.peer_owned_slots() >= 8 || explicit_other_ch) {
            return false;
        }
        if group {
            pos >= guard_tu(true) && pos < WINDOW_LAST_TU
        } else {
            true
        }
    }

    /// Whether a station has sent this node payload recently enough to count as present.
    ///
    /// Zero is "never", tested explicitly rather than left to arithmetic: a clock that has
    /// not been running for [`PEER_LIVE_US`] yet would otherwise read as fresh evidence at
    /// start-up.
    fn peer_live(&self, now_us: u64) -> bool {
        if self.last_data_us == 0 || now_us.saturating_sub(self.last_data_us) > PEER_LIVE_US {
            return false;
        }
        // Evidence heard in an owned slot (e.g. a TCP ACK at the end of slot 7) does NOT
        // prove the peer stayed on our channel after crossing into an explicit off-channel
        // slot (e.g. channel-6 slot 8). However, if the believed map only marks this slot as
        // `0` (idle/unassigned in a stale sparse discovery map), recent payload within
        // `PEER_LIVE_US` proves the peer has already woken up on our channel — never hold
        // slow-start TCP ACKs for 327+ ms waiting for the expanded map to be adopted.
        let explicit_other_ch = matches!(
            self.schedule.peer_slot_channel(now_us),
            Some(ch) if ch != 0 && ch != self.schedule.channel()
        );
        !(explicit_other_ch
            && self.schedule.slot_index(self.last_data_us) != self.schedule.slot_index(now_us))
    }

    /// How far into the slot this instant sits, in time units from the boundary.
    ///
    /// The inverse of `next_slot_tu`, and the coordinate the window is defined in: the
    /// guard is measured from zero and [`WINDOW_LAST_TU`] from the same place.
    fn slot_position_tu(&self, now_us: u64) -> u8 {
        SLOT_TU.saturating_sub(self.schedule.next_slot_tu(now_us))
    }

    /// How long a frame of this size holds the air, at the configured rate.
    ///
    /// Bits divided by rate, plus a fixed allowance for SIFS, the ack the peer will send
    /// in reply, and the backoff before the next frame can start. Without the allowance a
    /// burst back-to-back at line rate would overrun its own window.
    ///
    /// Takes the rate rather than `self` because the one caller is in the middle of
    /// holding the head of the queue, and a method on all of `self` cannot be reached from
    /// there.
    fn air_time_us(rate_mbps: u8, frame_len: usize) -> u64 {
        (frame_len as u64 * 8) / u64::from(rate_mbps.max(1)) + 120
    }

    /// Whether `frame` carries a radiotap CHANNEL frequency belonging to a different channel
    /// than `self.schedule.channel()` (e.g. a peer frame overheard on ch 36 during an MCC
    /// excursion away from ch 149). Frames without a radiotap CHANNEL field return `false`.
    fn is_off_channel_frame(&self, frame: &[u8]) -> bool {
        matches!(
            frame::phy_mhz(frame).and_then(frame::channel_of_mhz),
            Some(ch) if ch != self.schedule.channel()
        )
    }

    /// Move one frame from the air to the tunnel.
    ///
    /// `now_us` is the instant the frame was read, on the same clock the schedule runs
    /// on. It is passed in rather than sampled here because the caller already reads it
    /// once per drain and a frame stamped twice would be compared against a boundary it
    /// did not arrive at.
    pub fn down_step(&mut self, buf: &mut [u8], now_us: u64) -> io::Result<Step> {
        let Some(len) = self.radio.recv(buf)? else {
            return Ok(Step::Empty);
        };
        let frame = &buf[..len];
        // Before any parsing that might reject the frame: where it arrived is a fact about
        // the radio, not about the frame's contents, and a malformed frame is still
        // evidence of which channel the radio was listening on.
        if let Some(mhz) = frame::phy_mhz(frame) {
            self.phy_mhz = Some(mhz);
        }
        let off_channel_rx = self.is_off_channel_frame(frame);
        // 802.11 QoS A-MSDU data frames carry multiple AWDL IPv6 subframes behind one MAC
        // header (used by iPhone whenever our ADDBA Response advertises A-MSDU Supported).
        let mut amsdu_forwarded = false;
        let mut amsdu_seen = false;
        if let Some((outer_src, _)) = frame::visit_amsdu_ipv6(frame, |sub| {
            amsdu_seen = true;
            if sub.src == self.node.addr {
                self.stats.rx_echo += 1;
                return;
            }
            self.note_dms_peer(sub.src, now_us);
            if !off_channel_rx
                && (self.data_peer == Some(sub.src)
                    || self.peer == Some(sub.src)
                    || (self.data_peer.is_none() && self.peer.is_none())
                    || sub.dst == self.node.addr)
            {
                self.last_data_us = now_us;
            }
            if self.peer == Some(sub.src) {
                self.last_anchor_us = now_us;
            }
            if !off_channel_rx {
                self.note_heard_for_park(sub.src, now_us, false);
            }
            if sub.dst != self.node.addr && !sub.dst.is_group() {
                self.stats.rx_not_ours += 1;
                return;
            }
            if sub.dst == self.node.addr {
                self.note_data_peer(sub.src, sub.packet.len(), now_us);
                if sub.packet.len() >= PARK_RX_BULK_BYTES && self.peer == Some(sub.src) {
                    self.rx_bulk_us = now_us;
                }
            }
            match self.tunnel.send(sub.packet) {
                Ok(()) => {
                    self.stats.rx_packets += 1;
                    self.stats.rx_bytes += sub.packet.len() as u64;
                    self.last_unicast_or_rx_us = now_us;
                    amsdu_forwarded = true;
                }
                Err(_) => {
                    self.stats.rx_errors += 1;
                }
            }
        }) {
            if !amsdu_seen {
                if outer_src == self.node.addr {
                    self.stats.rx_echo += 1;
                } else {
                    self.stats.rx_other += 1;
                }
            }
            return Ok(if amsdu_forwarded {
                Step::Forwarded
            } else {
                Step::Discarded
            });
        }
        match frame::parse(frame) {
            None => {
                self.stats.rx_malformed += 1;
                Ok(Step::Discarded)
            }
            Some(Inbound::Other { src, .. }) => {
                if src == self.node.addr {
                    self.stats.rx_echo += 1;
                } else {
                    self.stats.rx_other += 1;
                    if let Some(resp) = frame::parse_addba_response(frame) {
                        self.handle_addba_response(resp);
                    }
                    // Every action frame on the channel is a peer saying where it is in
                    // time. Nothing above this layer reads that, and a link that ignores
                    // it broadcasts into a receiver whose window is somewhere else.
                    self.listen(src, frame, now_us);
                }
                Ok(Step::Discarded)
            }
            Some(Inbound::Ipv6 { src, dst, packet }) => {
                if src == self.node.addr {
                    self.stats.rx_echo += 1;
                    return Ok(Step::Discarded);
                }
                self.note_dms_peer(src, now_us);
                // Record liveness for our active peer, traffic addressed to us, or before any
                // peer has been chosen, so unrelated third-party Apple traffic cannot falsely
                // open `live_override` during an off-channel slot. Off-channel MCC captures
                // prove the peer is elsewhere, not on our channel.
                if !off_channel_rx
                    && (self.data_peer == Some(src)
                        || self.peer == Some(src)
                        || (self.data_peer.is_none() && self.peer.is_none())
                        || dst == self.node.addr)
                {
                    self.last_data_us = now_us;
                }
                // 2026-11-30：**数据帧也是在场证据。**
                //
                // `last_anchor_us` 原来只由带时钟的 presence 帧刷新（约 113 ms 一次），
                // 而一台正在传输的 iPhone 中间可以连着几秒不发 action 帧 —— 它忙着发数据。
                // 结果 `peer_age` 在传输中一路涨，看起来像「对端走了」，而它其实正在给我们
                // 灌几十兆。houji-airdrop 在同样位置有这条注释（`node.rs` 的
                // "Data proves a peer is still there", patch owl-07），我们漏了。
                //
                // 刷新它同时也是给 `PEER_SILENCE_US` 那条释放规则续命：一条从对端来的数据帧
                // 比任何时钟都更能说明它还在。
                if self.peer == Some(src) {
                    self.last_anchor_us = now_us;
                }
                if !off_channel_rx {
                    self.note_heard_for_park(src, now_us, false);
                }
                if dst != self.node.addr && !dst.is_group() {
                    self.stats.rx_not_ours += 1;
                    return Ok(Step::Discarded);
                }
                if dst == self.node.addr {
                    self.note_data_peer(src, packet.len(), now_us);
                    if packet.len() >= PARK_RX_BULK_BYTES && self.peer == Some(src) {
                        self.rx_bulk_us = now_us;
                    }
                }
                match self.tunnel.send(packet) {
                    Ok(()) => {
                        self.stats.rx_packets += 1;
                        self.stats.rx_bytes += packet.len() as u64;
                        self.last_unicast_or_rx_us = now_us;
                        Ok(Step::Forwarded)
                    }
                    Err(_) => {
                        self.stats.rx_errors += 1;
                        Ok(Step::Discarded)
                    }
                }
            }
        }
    }

    /// Convenience wrapper over [`Link::down_step`] returning `true` when a packet was forwarded.
    pub fn down(&mut self, buf: &mut [u8], now_us: u64) -> io::Result<bool> {
        Ok(matches!(self.down_step(buf, now_us)?, Step::Forwarded))
    }

    fn note_tx_bulk(&mut self, dst: Mac, now_us: u64) {
        if self.tx_bulk_peer == Some(dst)
            && now_us.saturating_sub(self.tx_bulk_last_us) <= TX_BULK_HOLD_US
        {
            self.tx_bulk_streak = self.tx_bulk_streak.saturating_add(1);
        } else {
            self.tx_bulk_peer = Some(dst);
            self.tx_bulk_streak = 1;
        }
        self.tx_bulk_last_us = now_us;
    }

    fn is_tx_bulk_active(&self, dst: Mac, now_us: u64) -> bool {
        self.tx_bulk_peer == Some(dst)
            && self.tx_bulk_streak >= TX_BULK_STREAK_MIN
            && now_us.saturating_sub(self.tx_bulk_last_us) <= TX_BULK_HOLD_US
    }

    /// Update the active unicast `data_peer` without letting small background control/mDNS/probe
    /// frames from a second awake peer (such as PC `nekodrop`) hijack the AWDL anchor mid-transfer
    /// and thrash `peer_map` / clock sync.
    fn note_data_peer(&mut self, peer: Mac, pkt_len: usize, now_us: u64) {
        const BULK_DATA_PEER_MIN_BYTES: usize = 512;
        const DATA_PEER_HOLD_US: u64 = 2_000_000;
        let is_bulk = pkt_len >= BULK_DATA_PEER_MIN_BYTES;

        if self.data_peer == Some(peer) {
            self.data_peer_us = now_us;
            if is_bulk {
                self.data_peer_bulk_us = now_us;
            }
            return;
        }
        if is_bulk {
            self.data_peer = Some(peer);
            self.data_peer_us = now_us;
            self.data_peer_bulk_us = now_us;
            return;
        }
        // Small control/mDNS/probe packet from a different peer: do not steal the anchor while
        // the current data_peer was recently active (especially during bulk transfer).
        let current_bulk_active = self.data_peer.is_some()
            && self.data_peer_bulk_us != 0
            && now_us.saturating_sub(self.data_peer_bulk_us) <= DATA_PEER_HOLD_US;
        let current_recent = self.data_peer.is_some()
            && now_us.saturating_sub(self.data_peer_us) <= DATA_PEER_HOLD_US;
        if !current_bulk_active && !current_recent {
            self.data_peer = Some(peer);
            self.data_peer_us = now_us;
            self.data_peer_bulk_us = 0;
        }
    }

    /// Read what a peer's presence frame says and act on the two separate halves of it.
    ///
    /// A presence frame carries an election and a clock, and this link needs both for
    /// different reasons:
    ///
    /// * **The clock** is adopted unconditionally. A node receives in the same window it
    ///   transmits in, so the phase of the peer's frame is the slot map of the only place
    ///   worth aiming at. Without this we are a node nobody can hear: the frames are
    ///   well formed, leave the antenna, and land while the peer's receiver is elsewhere
    ///   in the superframe.
    /// * **The election** is a comparison, not a reflex. Copying the peer's master
    ///   unconditionally is what kept this node a follower of a peer it outranks, which
    ///   is a follower's frame carrying a winner's rank — a combination no peer can
    ///   reconcile and every peer resolves by ignoring us.
    /// * **The map** is adopted, because the clock alone says when a slot begins and not
    ///   whether the peer is on this channel while it lasts. See
    ///   [`action::map_of`] for what that cost while it was ignored.
    ///
    /// The order matters for one reason only: the phase error has to be measured against
    /// the clock that is about to be replaced, so it is read before [`Schedule::follow`]
    /// and not after.
    fn listen(&mut self, src: Mac, frame: &[u8], now_us: u64) {
        let Some((next_tu, aw_counter)) = action::clock_of(frame) else {
            return;
        };
        self.note_dms_peer(src, now_us);
        // Before the identity test, because the whole point is that the identity may be
        // stale: a device that has been silent for [`PEER_SILENCE_US`] has left, and the
        // frame in hand is evidence of who is actually there. Released and re-locked in
        // one step rather than dropped and picked up later, so the frame that proves the
        // old anchor dead is also the frame the new one is taken from.
        let prefer_data_peer = self.peer.is_some()
            && self.peer != Some(src)
            && self.data_peer == Some(src)
            && now_us.saturating_sub(self.data_peer_us) <= PEER_SILENCE_US;
        if prefer_data_peer
            || (self.peer.is_some() && now_us.saturating_sub(self.last_anchor_us) > PEER_SILENCE_US)
        {
            self.peer = None;
            self.schedule.forget_peer();
            self.node.reset_master();
            self.anchor_rejects = 0;
            self.stats.anchor_released += 1;
        }
        let adopted = self.peer.is_none();
        if adopted {
            self.peer = Some(src);
            self.peer_tlvs = action::tlvs(frame)
                .map(|list| list.iter().map(|tlv| (tlv.kind, tlv.body.len())).collect());
        }
        if self.peer != Some(src) {
            // Not the node whose clock we keep. Its phase describes a superframe we are
            // not on, and following it would be following two schedules at once.
            return;
        }
        let off_channel_rx = self.is_off_channel_frame(frame);
        // Reachable at all is proof of life, and it is refreshed before the clock is used
        // rather than after: a frame from this node that this crate cannot read a clock
        // out of is still a reason not to hand the anchor to somebody else.
        self.last_anchor_us = now_us;
        if !off_channel_rx {
            self.note_heard_for_park(src, now_us, true);
        }

        // 刚认下的对端：把 MIF 拉到 20 ms 内。它此刻正在扫，而我们的名字只在 MIF 里，
        // 等半个时隙（约 56 ms）之后再发就等于让它的这一轮白扫。只提前、不推后。
        if adopted {
            let soon = now_us + FAST_MIF_DELAY_US;
            self.next_mif_us = Some(match self.next_mif_us {
                Some(due) if due <= soon => due,
                _ => soon,
            });
        }

        if let Some(theirs) = action::election_of(frame) {
            if !self.node.outranks(&theirs) {
                self.node.follow(
                    theirs.master,
                    src,
                    theirs.height.saturating_add(1),
                    theirs.master_metric,
                    theirs.master_counter,
                );
            }
        }

        // The map, if the frame names one this node can use. Belief, not adoption: it is
        // recorded so the gate knows when the peer is on this channel, and it is never
        // written into what this node announces. Announcing a peer's map back at it says
        // "I am reachable in these five slots" about a radio that never leaves its
        // channel, and the peer then sends only in those five — which is measurable, and
        // was measured: while this node echoed the phone's map it received 8 packets on
        // the channel the phone had two slots of, and 46 on the one it had six.
        //
        // The peer test is already done above: only the node whose clock is kept is worth
        // believing, because a stranger's map describes a superframe this node is not on.
        // The legacy implementation also refused a peer's map while it was master; that
        // guard protected its own announcement, which cannot be overwritten here, and
        // copying it would put the gate back to asking nothing — which is the state that
        // transmitted into fourteen vacant slots out of sixteen.
        let mut map_adopted = false;
        if let Some(theirs) = action::map_of(frame) {
            match self.schedule.offer_map(theirs, now_us) {
                MapVerdict::Refused => self.stats.maps_refused += 1,
                MapVerdict::Held => self.stats.maps_held += 1,
                MapVerdict::Adopted => {
                    self.stats.maps_adopted += 1;
                    map_adopted = true;
                    if self.sparse_discovery {
                        let ch = self.schedule.channel();
                        let desired = self.sparse_slots_for_peer(ch);
                        if self.schedule.slots() != &desired {
                            self.schedule.announce(desired);
                            self.mif_urgent = true;
                        }
                    }
                }
                MapVerdict::Believed | MapVerdict::Learning(_) => {}
            }
        }

        // An action frame overheard on another channel during an MCC excursion (e.g.
        // `phy=36!5180MHz` while this node announces ch 149) still proves liveness and
        // carries the peer's channel map, but its receive timestamp includes arbitrary
        // MCC switching/queueing delay. Once this link already has an anchored clock,
        // do not let off-channel frames pull the slot phase or consume `anchor_rejects`.
        if off_channel_rx && !adopted && self.stats.anchored > 0 {
            return;
        }

        // Both halves of the announcement are needed: the counter says how many slots
        // apart the two grids are and `next_tu` where inside one. Passing only `next_tu`
        // caps the reading at half a slot and makes the refusal below unreachable.
        let err = self.schedule.error_tu(now_us, next_tu, aw_counter);
        self.phase_err_tu = err;
        let abs_err = err.unsigned_abs();
        // When an already-anchored peer with a believed map roams and adopts a NEW
        // slot map (`maps_adopted > 1`), snap to its matching phase immediately so we
        // never apply the new slot mask against a stale pre-roam clock for 4-8 seconds.
        let snap_for_map = map_adopted && self.stats.maps_adopted > 1 && self.stats.anchored > 0;
        let whole_slot = abs_err >= u32::from(SLOT_TU / 2);
        if !snap_for_map && whole_slot && self.anchor_rejects < ANCHOR_REJECT_LIMIT {
            self.anchor_rejects += 1;
            return;
        }
        let sub_slot_jitter = !snap_for_map
            && !adopted
            && self.stats.anchored > 0
            && !whole_slot
            && abs_err >= ANCHOR_JITTER_TU;
        if sub_slot_jitter && self.anchor_rejects < ANCHOR_JITTER_LIMIT {
            self.anchor_rejects += 1;
            return;
        }
        self.anchor_rejects = 0;
        self.schedule.follow(now_us, next_tu, aw_counter);
        self.stats.anchored += 1;
    }

    /// The node whose clock this link keeps, once one has been heard.
    pub fn peer(&self) -> Option<Mac> {
        self.peer
    }

    /// 认下对端时它那条 presence 帧里的 TLV 清单，`None` 表示还没认下。
    ///
    /// 只用于取证：`awdld` 在认下对端的第一拍把它打进日志，用来确认 Version 与
    /// Device Class 这两个 TLV 在这台 iPhone 上到底是哪两个 type、有多长。
    pub fn peer_tlvs(&self) -> Option<&[(u8, usize)]> {
        self.peer_tlvs.as_deref()
    }

    /// How long since the node named by [`Self::peer`] was last heard, in milliseconds.
    ///
    /// `None` when no peer is chosen, or when one is and it has not been heard yet. The
    /// number is the age of [`Self::last_anchor_us`], which is refreshed by the presence
    /// frames that carry the peer's clock — one every ~113 ms while it is on the air.
    ///
    /// Added 2026-11-30 for the device list. iOS decides "a device is next to me" from
    /// these link-layer presences, not from mDNS, which is why its list reacts in one to
    /// two seconds while an mDNS-silence rule can only answer in tens. This getter is the
    /// same evidence, exposed so the list can be as quick without changing what the link
    /// itself believes.
    pub fn peer_age_ms(&self, now_us: u64) -> Option<u64> {
        self.peer?;
        if self.last_anchor_us == 0 {
            return None;
        }
        Some(now_us.saturating_sub(self.last_anchor_us) / 1_000)
    }

    /// How far off the peer's slot boundary this node was at the last frame, in TU.
    pub fn phase_err_tu(&self) -> i32 {
        self.phase_err_tu
    }

    /// The frequency the radio was actually receiving on, as the driver stamped it.
    ///
    /// `None` until a frame arrives that carries a channel field — frames this crate
    /// injects have a nine-byte header with no such field, so the first evidence comes
    /// from a peer. That is the point: a self-report would only repeat what `--channel`
    /// already said.
    pub fn phy_mhz(&self) -> Option<u16> {
        self.phy_mhz
    }

    /// Whether the radio is receiving somewhere other than the channel this node
    /// announces, once there is evidence either way.
    ///
    /// The most expensive single mismatch in this crate: the announcement names slots on
    /// one channel, the receiver sits on another, and every frame aimed at those slots
    /// lands in a window that never opens. Nothing upstream can see it, because the link
    /// still reports a peer, a phase error and a rising transmit count.
    pub fn off_channel(&self) -> bool {
        match self.phy_channel() {
            Some(ch) => ch != self.node.channel,
            None => false,
        }
    }

    /// The channel the radio is receiving on, once a frame has said.
    pub fn phy_channel(&self) -> Option<u8> {
        self.phy_mhz.and_then(frame::channel_of_mhz)
    }

    /// Send whatever presence frame is due: a PSF on its period, a MIF at the mid-slot.
    ///
    /// Returns whether anything went out, so a caller driving a timer knows to reset it.
    ///
    /// # Two frames, because they answer two questions
    ///
    /// A PSF carries the clock and the channel map; a MIF carries all of that *and* the
    /// host name. AWDL-17 has a peer refuse to treat a sender as a node at all until it
    /// has a name for it, so a node that sends only PSFs is one whose frames are heard
    /// and whose address never enters any peer's table: no mDNS, no answer, nothing to
    /// address. This implementation used to send three MIFs in its first third of a
    /// second and then fall back to PSF alone for the rest of its life — long enough to
    /// look correct in a log that counts presence frames, and never long enough to be
    /// heard by a peer that joined the channel afterwards.
    ///
    /// The cadence is the legacy one: a MIF every slot, half a slot after the boundary
    /// the most recent PSF announced. Deriving it from the announcement rather than from
    /// the wall clock is what makes the two frames describe the same superframe; a MIF
    /// scheduled from `now` alone would drift with the loop's own latency and eventually
    /// land in a window the PSF never claimed.
    pub fn announce(&mut self, now_us: u64) -> io::Result<bool> {
        let mut sent = false;
        // Read before the PSF block below rewrites it: a MIF that is already due is not
        // cancelled by a PSF going out, and dropping it is the difference between naming
        // this node once a period and naming it once a slot.
        let pending_mif = self.next_mif_us;

        let psf_due = match self.last_presence_us {
            None => true,
            Some(last) => now_us.saturating_sub(last) >= u64::from(PSF_INTERVAL_TU) * TU_US,
        };
        if psf_due {
            sent |= self.send_presence(now_us, false);
            self.last_presence_us = Some(now_us);
            // Half a slot past the boundary this PSF just named.
            let to_boundary = u64::from(self.schedule.next_slot_tu(now_us)) % u64::from(SLOT_TU);
            let scheduled = now_us + to_boundary * TU_US + u64::from(SLOT_TU) * TU_US / 2;
            self.next_mif_us = Some(match pending_mif {
                Some(due) if due < scheduled => due,
                _ => scheduled,
            });
        }

        if let Some(due) = self.next_mif_us {
            if now_us >= due {
                let on_social = self.schedule.slot_channel(now_us) == self.schedule.channel();
                if !self.sparse_discovery || on_social || self.mif_urgent {
                    sent |= self.send_presence(now_us, true);
                    self.mif_urgent = false;
                }
                // Mid-slot to mid-slot is exactly one slot, so the phase tracks itself
                // and a late wakeup costs one frame's timing rather than the offset.
                self.next_mif_us = Some(now_us + u64::from(SLOT_TU) * TU_US);
            }
        }

        Ok(sent)
    }

    /// Build, count and transmit one presence frame.
    fn send_presence(&mut self, now_us: u64, mif: bool) -> bool {
        let frame = action::presence(
            &self.node,
            &self.schedule,
            now_us,
            self.seq,
            mif,
            self.rate_mbps,
        );
        self.seq = self.seq.wrapping_add(1);
        self.stats.presence += 1;
        if mif {
            self.stats.mif += 1;
        }
        match self.radio.send(&frame) {
            Ok(()) => true,
            Err(_) => {
                self.stats.tx_errors += 1;
                false
            }
        }
    }

    /// How long until the next presence frame of either kind is due, in microseconds.
    pub fn presence_due_in(&self, now_us: u64) -> u64 {
        let psf = match self.last_presence_us {
            None => 0,
            Some(last) => {
                let interval = u64::from(PSF_INTERVAL_TU) * TU_US;
                interval.saturating_sub(now_us.saturating_sub(last))
            }
        };
        let mif = match self.next_mif_us {
            None => 0,
            Some(due) => due.saturating_sub(now_us),
        };
        psf.min(mif)
    }

    /// How long the loop may sleep before it has to come back, in microseconds.
    ///
    /// The question the daemon actually asks, and the only correct place to ask it: the
    /// answer is the earlier of the two timers, and taking the minimum of them outside
    /// this function is what made the daemon burn a core. [`send_due_in`] answers zero
    /// both for "a queued frame may go now" and for "nothing is queued" — honest for its
    /// own question, fatal through a `min`, because the second zero then becomes a zero
    /// timeout on `poll` and the loop never blocks: an idle link spun at ~92 % of one
    /// core on the device, and an idle link is what a link is most of the time.
    ///
    /// So the empty queue is handled here, where both timers are visible, and it means
    /// "the presence timer is the only thing left to wait for".
    ///
    /// [`send_due_in`]: Self::send_due_in
    pub fn wake_in(&self, now_us: u64) -> u64 {
        let mut presence = self.presence_due_in(now_us);
        // A pending reopen is a deadline of its own: the queue may be empty while the
        // sender sits in a zero window waiting for it.
        if let Some(due) = self.reopen_due_us(now_us) {
            presence = presence.min(due.saturating_sub(now_us));
        }
        if self.queue.is_empty() {
            return presence;
        }
        presence.min(self.send_due_in(now_us))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::schedule::{SLOTS, SLOT_US};

    /// A radio and a tunnel that keep their frames in a queue.
    struct Mock {
        inbound: Vec<Vec<u8>>,
        outbound: Vec<Vec<u8>>,
    }

    impl Mock {
        fn new() -> Self {
            Mock {
                inbound: Vec::new(),
                outbound: Vec::new(),
            }
        }
    }

    impl Radio for Mock {
        fn recv(&mut self, buf: &mut [u8]) -> io::Result<Option<usize>> {
            if self.inbound.is_empty() {
                return Ok(None);
            }
            let frame = self.inbound.remove(0);
            let n = frame.len().min(buf.len());
            buf[..n].copy_from_slice(&frame[..n]);
            Ok(Some(n))
        }
        fn send(&mut self, frame: &[u8]) -> io::Result<()> {
            self.outbound.push(frame.to_vec());
            Ok(())
        }
    }

    impl Tunnel for Mock {
        fn recv(&mut self, buf: &mut [u8]) -> io::Result<Option<usize>> {
            if self.inbound.is_empty() {
                return Ok(None);
            }
            let packet = self.inbound.remove(0);
            let n = packet.len().min(buf.len());
            buf[..n].copy_from_slice(&packet[..n]);
            Ok(Some(n))
        }
        fn send(&mut self, packet: &[u8]) -> io::Result<()> {
            self.outbound.push(packet.to_vec());
            Ok(())
        }
    }

    fn node() -> NodeInfo {
        NodeInfo::master_of(
            Mac::parse("ee:aa:d3:d0:cb:f1").expect("valid"),
            "PJZ110N",
            149,
        )
    }

    fn peer() -> Mac {
        Mac::parse("2a:d8:dc:5d:8c:5a").expect("valid")
    }

    /// The peer as it appears in a frame it sent: same address, its own name.
    fn peer_node() -> NodeInfo {
        NodeInfo::master_of(peer(), "iPhone", 149)
    }

    fn ipv6_to(dst: &[u8; 16], payload: usize) -> Vec<u8> {
        let mut out = vec![0u8; 40 + payload];
        out[0] = 0x60;
        out[4..6].copy_from_slice(&(payload as u16).to_be_bytes());
        out[6] = 17;
        out[7] = 64;
        out[24..40].copy_from_slice(dst);
        out
    }

    /// Where the schedule is anchored. Every timestamp below is relative to it.
    const ANCHOR_US: u64 = 1_000_000;

    fn link() -> Link<Mock, Mock> {
        Link::new(Mock::new(), Mock::new(), node(), ANCHOR_US, 36)
    }

    /// A link that sends each packet once.
    ///
    /// Used by the tests about framing, the guard and the channel gate, where the subject
    /// is one frame and its timing rather than the repetition across the slot. A repeated
    /// packet also has to fit four copies into the window, and those tests start a third of
    /// the way in — a burst there is the very thing [`Link::flush`] now holds back.
    fn single_link() -> Link<Mock, Mock> {
        let mut l = link();
        l.set_burst(1);
        l
    }

    /// One time unit into the slot: inside the guard, so nothing may start here.
    fn guarded_us() -> u64 {
        ANCHOR_US + TU_US
    }

    /// Thirty time units into the slot: past either guard, inside the window.
    fn open_us() -> u64 {
        ANCHOR_US + 30 * TU_US
    }

    /// The first instant past the unicast guard, which is where a repeated packet has to
    /// start: four copies sixteen TU apart have to finish before the window closes.
    fn guard_edge_us() -> u64 {
        ANCHOR_US + u64::from(UNICAST_GUARD_TU) * TU_US
    }

    #[test]
    fn a_frame_waits_for_a_slot_the_peer_spends_on_this_channel() {
        let mut l = single_link();
        // The peer's sequence: slots 0, 1 and 8 on the social channel, with a six-slot gap
        // spent where this radio does not go. That shape is why four copies inside one slot
        // are one attempt and not four — the copies share the slot's fate, not each other's
        // independence.
        let mut map = [6u8; SLOTS];
        map[0] = 149;
        map[1] = 149;
        map[8] = 149;
        l.schedule.offer_map(map, ANCHOR_US);
        l.schedule.offer_map(map, ANCHOR_US);
        l.schedule.offer_map(map, ANCHOR_US);

        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, 0).expect("up"));

        // Slot 4 is inside the gap: nothing may start there however far into it the clock
        // is, and the wait crosses the gap to slot 8 rather than to the next boundary.
        let in_the_gap = ANCHOR_US + 4 * SLOT_US + 30 * TU_US;
        assert!(!l.schedule().owns_now(in_the_gap));
        assert_eq!(l.flush(in_the_gap), 0);
        assert!(
            l.radio.outbound.is_empty(),
            "nothing leaves into a vacant slot"
        );
        let wait = l.send_due_in(in_the_gap);
        // Across the gap to slot 8's boundary, plus the off-channel return guard the frame
        // has to keep from it: three slots and OFF_CHAN_START_TU, not one boundary.
        assert_eq!(
            wait,
            SLOT_US - 30 * TU_US + 3 * SLOT_US + u64::from(OFF_CHAN_START_TU) * TU_US
        );
        assert!(
            l.schedule().owns_now(in_the_gap + wait),
            "the wait ends in slot 8"
        );

        // And a slot the peer is on this channel for takes the frame.
        let in_our_slot = ANCHOR_US + SLOT_US + 30 * TU_US;
        assert!(l.schedule().owns_now(in_our_slot));
        assert_eq!(l.flush(in_our_slot), 1);
        assert_eq!(l.stats.tx_packets, 1);
    }

    #[test]
    fn payload_from_the_peer_opens_a_slot_its_own_map_closed() {
        // The receive direction, which is where the waits were. The peer's map names two
        // slots of sixteen on this channel — the shape actually read off the air — so an
        // ack queued anywhere else waits up to half a sequence. Payload from the peer in
        // that gap proves its radio is here and is blocked on that ack, and that reading
        // outranks the forecast.
        let mut l = single_link();
        let mut map = [6u8; SLOTS];
        map[2] = 149;
        map[9] = 149;
        for _ in 0..3 {
            l.schedule.offer_map(map, ANCHOR_US);
        }

        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, ANCHOR_US).expect("up"));

        let in_the_gap = ANCHOR_US + 5 * SLOT_US + 30 * TU_US;
        assert!(
            !l.schedule().owns_now(in_the_gap),
            "slot 5 is the peer's channel 6"
        );
        assert_eq!(
            l.flush(in_the_gap),
            0,
            "no payload heard yet, so the map rules"
        );
        assert_eq!(l.stats.tx_live, 0);
        // And the loop would have slept until slot 9: four slots and a guard away.
        assert!(l.send_due_in(in_the_gap) > 3 * SLOT_US);

        let payload = ipv6_to(&node().addr.link_local(), 64);
        let from_peer = frame::data_frame(peer(), node().addr, 7, 7, &payload, 36);
        l.radio.inbound.push(from_peer);
        assert!(l.down(&mut buf, in_the_gap + 1_000).expect("down"));

        let after = in_the_gap + 1_000 + TU_US;
        assert_eq!(l.flush(after), 1, "the ack goes out four slots early");
        assert_eq!(
            l.stats.tx_live, 1,
            "and the counter says which gate opened it"
        );
        // The wait is still charged from when the packet was queued, which here was four
        // slots before the evidence arrived — so it lands in the over-16-ms bucket even
        // though the frame left at the first instant the override allowed. That is the
        // honest reading of this number: in a transfer the ack is queued *after* the
        // payload that provokes it, and then the same path records the time unit instead
        // of the sequence. `live` is what says the path was taken; `wait` is what says how
        // long the packet had already been sitting.
        assert_eq!(l.stats.tx_wait_n, 1);
        assert_eq!(
            l.stats.tx_wait_buckets[6], 1,
            "queued long before the payload"
        );
        assert_eq!(l.stats.tx_wait_max_us, after - ANCHOR_US);
    }

    #[test]
    fn the_live_override_lasts_one_burst_period_and_no_longer() {
        // The override is evidence with a shelf life. The phone's bursts are 24.45 ms
        // apart, so one period of silence is the difference between a sender mid-stream
        // and a receiver that has left for its own slot — and a gate left open past that
        // is airtime spent on a channel nobody is listening to.
        let mut l = single_link();
        let mut map = [6u8; SLOTS];
        map[2] = 149;
        map[9] = 149;
        for _ in 0..3 {
            l.schedule.offer_map(map, ANCHOR_US);
        }

        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, ANCHOR_US).expect("up"));

        let heard_at = ANCHOR_US + 5 * SLOT_US + 30 * TU_US;
        let payload = ipv6_to(&node().addr.link_local(), 64);
        l.radio
            .inbound
            .push(frame::data_frame(peer(), node().addr, 7, 7, &payload, 36));
        assert!(l.down(&mut buf, heard_at).expect("down"));

        // One microsecond inside the period: still evidence.
        let inside = heard_at + PEER_LIVE_US;
        assert_eq!(l.flush(inside), 1);

        // Re-queue the same ack and ask again just past it. The slot is still one of the
        // peer's channel-6 slots, so the answer is the map's, which is no.
        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        assert!(l.up(&mut buf, inside).expect("up"));
        let outside = heard_at + PEER_LIVE_US + 1;
        assert_eq!(l.flush(outside), 0, "one microsecond late is not evidence");
        assert_eq!(l.stats.tx_live, 1, "unchanged by the second attempt");
    }

    #[test]
    fn switching_the_override_off_restores_the_map_exactly() {
        // What `--no-live` is for: the same link, the same payload, the same instant, with
        // the one bit flipped. Without this the only baseline available would be a log
        // from another day, on another channel, against another peer.
        let mut l = single_link();
        l.set_live_override(false);
        let mut map = [6u8; SLOTS];
        map[2] = 149;
        map[9] = 149;
        for _ in 0..3 {
            l.schedule.offer_map(map, ANCHOR_US);
        }

        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, ANCHOR_US).expect("up"));

        // A channel-6 slot, so the peer's map says no — and payload arrives one TU in.
        let in_the_gap = ANCHOR_US + 5 * SLOT_US;
        let payload = ipv6_to(&node().addr.link_local(), 64);
        l.radio
            .inbound
            .push(frame::data_frame(peer(), node().addr, 7, 7, &payload, 36));
        assert!(l.down(&mut buf, in_the_gap + 1_000).expect("down"));

        assert_eq!(
            l.flush(in_the_gap + 2_000),
            0,
            "the payload is heard and ignored"
        );
        assert_eq!(l.stats.tx_live, 0, "and counted as nothing");
        assert_eq!(l.stats.tx_wait_n, 0, "the ack has not left yet");
    }

    #[test]
    fn a_peers_map_gates_transmission_and_never_becomes_our_announcement() {
        // The whole defect in one test. The peer's map has to be believed — it is the only
        // statement about where the peer's receiver is — and it has to stay out of what
        // this node announces, because that would tell the peer to send to us in the same
        // five slots it happens to use.
        let mut l = link();
        let mut map = [6u8; SLOTS];
        map[0] = 149;
        let mut s = Schedule::anchored(ANCHOR_US, 149);
        s.announce(map);
        let frame = action::presence(&peer_node(), &s, ANCHOR_US, 1, false, 36);

        // One announcement is not a map. That is the difference between a peer whose map
        // flaps between two shapes and a schedule rewritten at frame rate.
        l.radio.inbound.push(frame.clone());
        let mut buf = [0u8; 4096];
        let _ = l.down(&mut buf, ANCHOR_US + 30 * TU_US);
        assert_eq!(
            l.schedule().peer_map(),
            None,
            "one frame is a reading, not a map"
        );
        assert!(l.schedule().owns_now(ANCHOR_US + 4 * SLOT_US + 30 * TU_US));

        for step in 1..3u64 {
            l.radio.inbound.push(frame.clone());
            let _ = l.down(&mut buf, ANCHOR_US + step * 200_000 + 30 * TU_US);
        }
        assert_eq!(
            l.schedule().peer_map(),
            Some(&map),
            "the peer's map, slot for slot"
        );
        assert_eq!(l.stats.maps_adopted, 1);
        assert_eq!(
            l.schedule().slots(),
            &[149u8; SLOTS],
            "and all sixteen of ours, because the radio never leaves 149"
        );
        assert!(
            !l.schedule().owns_now(ANCHOR_US + 4 * SLOT_US + 30 * TU_US),
            "slot 4 is one the peer spends elsewhere"
        );
    }

    #[test]
    fn the_frequency_comes_from_the_driver_and_can_disagree_with_the_announcement() {
        // `--channel` never reached the radio, so the number this node advertises and the
        // frequency its receiver actually sits on are two different facts. The link has to
        // report the second one, and has to say when they differ — otherwise a schedule
        // built on the wrong channel reads as a healthy link with a vanished peer.
        use crate::frame as f;

        fn driven(freq: u16) -> Vec<u8> {
            let mut h = Vec::new();
            h.extend_from_slice(&[0, 0]);
            h.extend_from_slice(&48u16.to_le_bytes());
            h.extend_from_slice(&0x4000_086fu32.to_le_bytes());
            h.extend_from_slice(&0u64.to_le_bytes());
            h.extend_from_slice(&[0x00, 0x18]); // FLAGS, RATE
            h.extend_from_slice(&freq.to_le_bytes());
            h.extend_from_slice(&0x0140u16.to_le_bytes());
            h.extend_from_slice(&[0u8; 26]);
            assert_eq!(h.len(), 48);
            h
        }

        let mut l = link();
        assert_eq!(l.phy_mhz(), None, "nothing heard yet, nothing to claim");
        assert!(!l.off_channel(), "and no evidence of a mismatch either");

        // A peer frame that arrived on 5745 while this node announces 149: agreement, and
        // the frequency is still reported.
        let mut frame149 = driven(5745);
        frame149.extend_from_slice(&[0u8; 40]);
        l.radio.inbound.push(frame149);
        let mut buf = [0u8; 4096];
        let _ = l.down(&mut buf, ANCHOR_US);
        assert_eq!(l.phy_mhz(), Some(5745));
        assert_eq!(l.phy_channel(), Some(149));
        assert!(
            !l.off_channel(),
            "5745 is channel 149, which is what we announce"
        );

        // The same node, a frame that arrived on 5220: the radio is on 44 and the
        // announcement is a fiction. This is the state the device was actually in for a
        // whole round while the status line showed nothing wrong.
        let mut frame44 = driven(5220);
        frame44.extend_from_slice(&[0u8; 40]);
        l.radio.inbound.push(frame44);
        let _ = l.down(&mut buf, ANCHOR_US + 200_000);
        assert_eq!(l.phy_channel(), Some(44));
        assert!(l.off_channel(), "44 against the 149 this node advertises");

        // Frames this crate injects carry a nine-byte header with no channel field, and
        // hearing one back must not be taken as evidence about the radio.
        let mut echo = f::radiotap(36).to_vec();
        echo.resize(64, 0);
        l.radio.inbound.push(echo);
        let _ = l.down(&mut buf, ANCHOR_US + 400_000);
        assert_eq!(
            l.phy_channel(),
            Some(44),
            "unchanged by a header with no frequency"
        );
    }

    #[test]
    fn a_peer_map_with_no_slot_on_this_channel_is_refused() {
        // Obeying it would be a permanent silence that reads exactly like a peer that went
        // away, so the gate stays as it was.
        let mut l = link();
        let mut s = Schedule::anchored(ANCHOR_US, 149);
        s.announce([6u8; SLOTS]);
        let frame = action::presence(&peer_node(), &s, ANCHOR_US, 1, false, 36);

        for step in 0..4u64 {
            l.radio.inbound.push(frame.clone());
            let mut buf = [0u8; 4096];
            let _ = l.down(&mut buf, ANCHOR_US + step * 200_000 + 30 * TU_US);
        }
        assert_eq!(l.schedule().peer_map(), None, "nothing believed");
        assert_eq!(l.stats.maps_refused, 4, "refused every time, not once");
        assert_eq!(l.schedule().slots(), &[149u8; SLOTS], "still all ours");
        assert!(l.schedule().owns_now(ANCHOR_US + 30 * TU_US));
    }

    #[test]
    fn a_packet_to_a_peer_leaves_as_a_frame_addressed_to_its_mac() {
        let mut l = single_link();
        let packet = ipv6_to(&peer().link_local(), 8);
        l.tunnel.inbound.push(packet.clone());
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, 1).expect("up"));
        assert_eq!(l.last_unicast_tx_us(), 1);
        // Queued, not sent: `flush` is what releases it into a slot window.
        assert!(l.radio.outbound.is_empty());
        assert_eq!(l.flush(open_us()), 1);

        let sent = &l.radio.outbound[0];
        match frame::parse(sent) {
            Some(Inbound::Ipv6 {
                src,
                dst,
                packet: got,
            }) => {
                assert_eq!(src, node().addr);
                assert_eq!(dst, peer());
                assert_eq!(got, &packet[..]);
            }
            other => panic!("expected a data frame, got {other:?}"),
        }
        assert_eq!(l.stats.tx_packets, 1);
        assert_eq!(l.stats.tx_bytes, packet.len() as u64);
    }

    /// 听见一台陌生对端，MIF 必须被提前到 20 ms 内。
    ///
    /// 名字与身份只在 MIF 里（AWDL-17）。原本它排在 PSF 之后半个时隙，对端扫到我们的
    /// 那一刻拿不到身份，只能等下一轮——这正是「面板打开后设备出现慢」的一截。
    #[test]
    fn hearing_a_new_peer_pulls_the_mif_forward() {
        let mut l = single_link();
        let heard_at = open_us();

        // 一条来自陌生对端的 presence 帧：把本机发出的那条的发送地址改成对端。
        // 直接调 `listen`，因为这里要验的是「认下对端之后 MIF 提前」，不是帧解析。
        assert!(l.announce(heard_at).expect("announce"));
        let mut theirs = l.radio.outbound.last().cloned().expect("a presence frame");
        theirs[10..16].copy_from_slice(&peer().bytes());
        l.listen(peer(), &theirs, heard_at);

        let due = l.next_mif_us.expect("a MIF should be scheduled");
        assert!(
            due <= heard_at + FAST_MIF_DELAY_US,
            "the MIF should be pulled forward, due in {} us",
            due - heard_at
        );
    }

    /// 传输中的 iPhone 可能几秒不发 action 帧，只发数据 —— 那也算它还在。
    ///
    /// 没有这一条时，`peer_age` 会在传输中一路涨（几秒到十几秒），拿它判活的界面会看到
    /// 「对面走了」，而实际上几十兆正在流进来。houji-airdrop 在同样位置有这条
    /// （`node.rs` 的 "Data proves a peer is still there"，patch owl-07）。
    #[test]
    fn a_data_frame_from_the_peer_counts_as_being_there() {
        let mut l = single_link();
        let mut buf = [0u8; 2048];

        // 直接把对端与「最后听到」摆成一条 presence 刚到的样子：这条用例要验的是
        // 「数据帧也算证据」，不是帧解析（解析另有它的用例）。
        let heard_at = open_us();
        l.peer = Some(peer());
        l.last_anchor_us = heard_at;
        let stale = heard_at + 5_000_000;
        let age_before = l.peer_age_ms(stale).expect("a peer with a clock");
        assert!(
            age_before >= 4_000,
            "the presence frame should have gone stale, got {age_before} ms"
        );

        // 只有数据帧到达，没有新的 presence。
        let payload = ipv6_to(&node().addr.link_local(), 64);
        l.radio
            .inbound
            .push(frame::data_frame(peer(), node().addr, 9, 9, &payload, 36));
        let _ = l.down(&mut buf, stale + 1_000);

        let age_after = l.peer_age_ms(stale + 1_000).expect("still a peer");
        assert_eq!(age_after, 0, "the data frame should have refreshed it");
    }

    #[test]
    fn a_multicast_packet_is_addressed_to_the_group_mac() {
        let mut l = single_link();
        let mut group = [0u8; 16];
        group[0] = 0xff;
        group[1] = 0x02;
        group[15] = 0xfb;
        l.tunnel.inbound.push(ipv6_to(&group, 4));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, 0).expect("up"));
        assert_eq!(l.flush(open_us()), 1);
        match frame::parse(&l.radio.outbound[0]) {
            Some(Inbound::Ipv6 { dst, .. }) => assert_eq!(dst, Mac::MDNS_V6),
            other => panic!("expected a data frame, got {other:?}"),
        }
    }

    #[test]
    fn a_queued_frame_waits_for_the_window_and_then_goes_out() {
        let mut l = single_link();
        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, 0).expect("up"));

        // Inside the head guard of an owned slot a frame waits only for the remaining
        // guard time in *this* slot (2 TU here), not a full extra 65.5 ms slot.
        let wait = l.send_due_in(guarded_us());
        assert_eq!(wait, 2 * TU_US);
        assert_eq!(l.flush(guarded_us()), 0);
        assert!(l.radio.outbound.is_empty(), "nothing leaves early");
        assert_eq!(l.stats.tx_packets, 0);

        // The same frame, as soon as the guard ends.
        assert_eq!(l.send_due_in(guarded_us() + wait), 0);
        assert_eq!(l.send_due_in(open_us()), 0);
        assert_eq!(l.flush(open_us()), 1);
        assert_eq!(l.radio.outbound.len(), 1);
        assert_eq!(l.stats.tx_packets, 1);
    }

    #[test]
    fn contiguous_same_channel_slots_skip_interior_guards_for_unicast() {
        let mut l = single_link();
        // 15 slots on ch 149 and slot 8 on ch 6 — the real active iPhone transfer map.
        let mut map = [149u8; SLOTS];
        map[8] = 6;
        for _ in 0..3 {
            l.schedule.offer_map(map, ANCHOR_US);
        }

        // Interior boundary (slot 2 -> slot 3, both 149): unicast is open at pos=60 AND pos=1.
        let slot2_tail = ANCHOR_US + 2 * SLOT_US + 60 * TU_US;
        let slot3_head = ANCHOR_US + 3 * SLOT_US + TU_US;
        assert!(
            l.window_open(slot2_tail, false),
            "149->149 skips tail guard"
        );
        assert!(
            l.window_open(slot3_head, false),
            "149->149 skips head guard"
        );
        // Multicast still honors its guards on interior boundaries.
        assert!(!l.window_open(slot2_tail, true));
        assert!(!l.window_open(slot3_head, true));

        // Channel-switch boundaries around slot 8 (ch 6): guards are kept!
        let slot7_tail = ANCHOR_US + 7 * SLOT_US + 60 * TU_US;
        let slot9_head = ANCHOR_US + 9 * SLOT_US + TU_US;
        assert!(!l.window_open(slot7_tail, false), "149->6 keeps tail guard");
        assert!(!l.window_open(slot9_head, false), "6->149 keeps head guard");

        // Waiting at slot 7 tail jumps straight past slot 8 (ch 6) to slot 9 + OFF_CHAN_START_TU.
        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, slot7_tail).expect("up"));
        assert_eq!(
            l.send_due_in(slot7_tail),
            4 * TU_US + SLOT_US + u64::from(OFF_CHAN_START_TU) * TU_US,
            "tail guard before ch6 jumps straight to slot 9 + off-channel start guard"
        );
    }

    #[test]
    fn the_wait_a_packet_spends_in_the_queue_is_measured() {
        let mut l = link();
        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        // Read out of the tunnel inside the guard, where nothing may start. The packet is
        // in this node's hands from this instant, and the peer is waiting on it.
        assert!(l.up(&mut buf, guarded_us()).expect("up"));
        assert_eq!(l.stats.tx_wait_n, 0, "queued is not waited");

        assert_eq!(l.flush(guarded_us()), 0, "the guard holds it");
        assert_eq!(l.stats.tx_wait_n, 0, "and nothing has waited yet");

        // The window opens two time units later. What the peer measures as its own round
        // trip starts here, and it is the distance the packet sat, not the airtime.
        let mut at = guard_edge_us();
        assert_eq!(l.flush(at), 1);
        assert_eq!(l.stats.tx_wait_n, 1);
        assert_eq!(l.stats.tx_wait_sum_us, at - guarded_us());
        assert_eq!(l.stats.tx_wait_max_us, at - guarded_us());
        assert_eq!(
            l.stats.tx_wait_buckets,
            [0, 0, 0, 1, 0, 0, 0],
            "two time units is the 2-4 ms bucket"
        );

        // The copies behind it are the same packet waiting again, and counting them would
        // multiply the wait by the copy count — the one number this is here to divide out.
        let first_at = at;
        for _ in 1..AW_BURST {
            at += u64::from(AW_PERIOD_TU) * TU_US;
            assert_eq!(l.flush(at), 1);
        }
        assert_eq!(l.stats.tx_wait_n, 1, "one packet, one wait");
        assert_eq!(l.stats.tx_wait_sum_us, first_at - guarded_us());
    }

    #[test]
    fn a_small_packet_is_repeated_across_the_slot() {
        let mut l = link();
        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, 0).expect("up"));

        // One copy per availability window, four to a slot, each a fresh frame: three
        // copies of one sequence number would be discarded as duplicates one layer above
        // the radio, which would look exactly like three windows that were tried and did
        // not work.
        let mut at = guard_edge_us();
        for _ in 0..AW_BURST {
            assert_eq!(l.flush(at), 1);
            at += u64::from(AW_PERIOD_TU) * TU_US;
        }
        assert_eq!(l.radio.outbound.len(), usize::from(AW_BURST));
        assert!(l.queue.is_empty(), "all four copies are spent");
        assert_eq!(l.stats.tx_packets, 1, "one packet, however many copies");
        assert!(
            l.radio.outbound.windows(2).all(|pair| pair[0] != pair[1]),
            "each copy carries its own sequence number"
        );
        for frame in &l.radio.outbound {
            assert!(matches!(frame::parse(frame), Some(Inbound::Ipv6 { .. })));
        }
    }

    #[test]
    fn a_small_packet_does_not_send_its_second_copy_early() {
        let mut l = link();
        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, 0).expect("up"));
        assert_eq!(l.flush(guard_edge_us()), 1);
        // The window is still open a moment later, but the next copy is not due for
        // another availability window and the whole point is that it arrives in a
        // different one.
        let due = l.send_due_in(guard_edge_us() + 1000);
        assert_eq!(due, u64::from(AW_PERIOD_TU) * TU_US - 1000);
        assert_eq!(l.flush(guard_edge_us() + 1000), 0);
    }

    #[test]
    fn a_waiting_copy_does_not_hold_the_packets_behind_it() {
        let mut l = link();
        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, 0).expect("up"));
        assert!(l.up(&mut buf, 0).expect("up"));

        // Both first copies leave in the same window. The queue used to be strict
        // first-in-first-out with `flush` and `send_due_in` both reading the head, so the
        // first packet's second copy — an availability window away — held the second
        // packet for sixteen milliseconds and every packet behind it for as long as the
        // queue was deep. On a transfer the queue is nothing but acknowledgements, and the
        // peer measures its round trip by when one comes back: forty-eight milliseconds of
        // that was `tx=23171p/76575f` in five seconds and `rx` that never passed 200 KB/s.
        assert_eq!(
            l.flush(guard_edge_us()),
            2,
            "both first copies, in one window"
        );
        assert_eq!(l.stats.tx_packets, 2);

        // And the two packets waiting on their second copies are still exactly one window
        // away, so nothing was sent early to get that second frame out.
        assert_eq!(
            l.send_due_in(guard_edge_us() + 1000),
            u64::from(AW_PERIOD_TU) * TU_US - 1000
        );
    }

    #[test]
    fn a_burst_late_in_the_window_sends_its_first_copy_at_once() {
        let mut l = link();
        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, 0).expect("up"));

        // Forty TU in, where the four copies do not fit: the second is due at 56 TU, the
        // window's far edge. The first copy goes anyway, and that is the measured
        // difference between 12/20 and 10/20 — a drain that waits for a slot with room for
        // the whole burst spends a window holding a packet whose first copy would have
        // been heard. Nothing is asked about the rest of the burst before the first one.
        let late = ANCHOR_US + 40 * TU_US;
        assert!(l.schedule().owns_now(late));
        assert_eq!(
            l.flush(late),
            1,
            "the first copy, without asking about the rest"
        );
        assert_eq!(l.radio.outbound.len(), 1);
        assert_eq!(l.stats.tx_packets, 1);

        // The copy behind it is due one availability window later, which lands past the
        // edge, so it does not start outside a window: it waits for the next slot this
        // node owns, the same arithmetic `edgeWaitUs` does. That is the whole of the
        // "spill": one copy spent, not one copy wasted, and no second guess about whether
        // the burst was worth starting.
        let due = late + u64::from(AW_PERIOD_TU) * TU_US;
        assert!(l.slot_position_tu(due) >= WINDOW_LAST_TU);
        assert_eq!(l.flush(due), 0, "56 TU is past the window");
        assert_eq!(
            l.send_due_in(due),
            l.schedule().next_slot_us(due) + 3 * TU_US
        );

        let next = ANCHOR_US + SLOT_US + 3 * TU_US;
        assert_eq!(l.flush(next), 1, "the second copy, in the slot after");
        assert_eq!(l.radio.outbound.len(), 2);
        assert_eq!(l.stats.tx_packets, 1, "still one packet");
    }

    #[test]
    fn a_burst_from_the_guard_edge_lies_inside_the_slot() {
        // The other half of the same rule: a burst that begins when the window opens puts
        // all four copies inside it, at 3, 19, 35 and 51 TU of a 64 TU slot — the last of
        // them still short of `WINDOW_LAST_TU`. This is the path a drain takes when the
        // loop wakes on `send_due_in`, which aims at the guard edge rather than at the
        // boundary, because a frame that starts at the boundary is the one a peer is
        // least likely to be listening for.
        let mut l = link();
        l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, 0).expect("up"));

        let mut at = guard_edge_us();
        assert_eq!(l.flush(at), 1, "the first copy");
        for _ in 1..AW_BURST {
            at += u64::from(AW_PERIOD_TU) * TU_US;
            assert!(
                l.slot_position_tu(at) < WINDOW_LAST_TU,
                "copy at {} TU is past the window",
                l.slot_position_tu(at)
            );
            assert_eq!(l.flush(at), 1);
        }
        assert_eq!(l.radio.outbound.len(), usize::from(AW_BURST));
        assert_eq!(l.stats.tx_packets, 1, "one packet, four copies");
    }

    #[test]
    fn asking_for_more_copies_than_a_slot_holds_is_clamped() {
        // A fifth copy can only be a copy in the next slot, and the next slot is the one
        // thing the window arithmetic cannot promise. The clamp is silent because the value
        // comes from a command line, and a run that asked for eight should behave like one
        // that asked for four rather than refuse to start.
        let mut l = link();
        l.set_burst(8);
        assert_eq!(l.burst(), BURST_LIMIT);
        l.set_burst(0);
        assert_eq!(l.burst(), 1, "never zero: a packet still has to go");
    }

    #[test]
    fn a_large_packet_bursts_into_one_window() {
        let mut l = link();
        for _ in 0..4 {
            l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 1400));
            let mut buf = [0u8; 2048];
            assert!(l.up(&mut buf, 0).expect("up"));
        }
        // Above `BURST_MAX` a second copy is air spent on bytes the peer already
        // has, so a large packet gets one — and the window then carries as many as fit,
        // advancing its own clock by each frame's airtime.
        assert_eq!(l.flush(open_us()), 4);
        assert_eq!(l.stats.tx_packets, 4);
        assert!(l.queue.is_empty());
    }

    #[test]
    fn a_group_frame_waits_for_the_wider_guard() {
        let mut l = single_link();
        let mut group = [0u8; 16];
        group[0] = 0xff;
        group[1] = 0x02;
        group[15] = 0xfb;
        l.tunnel.inbound.push(ipv6_to(&group, 4));
        let mut buf = [0u8; 2048];
        assert!(l.up(&mut buf, 0).expect("up"));
        // Eight time units in: past the unicast guard, still inside the multicast one.
        assert_eq!(l.flush(ANCHOR_US + 8 * TU_US), 0);
        assert!(l.radio.outbound.is_empty());
        assert_eq!(l.flush(open_us()), 1);
    }

    #[test]
    fn a_flood_is_dropped_rather_than_queued_without_end() {
        let mut l = link();
        let mut buf = [0u8; 2048];
        for _ in 0..QUEUE_LIMIT + 5 {
            l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
            assert!(l.up(&mut buf, 0).expect("up"));
        }
        // Counted rather than silent: a rising `drop` is the one sign that the offered
        // load has outrun the slot, and it is invisible in a packet count alone.
        assert_eq!(l.stats.tx_dropped, 5);
        assert_eq!(l.queue.len(), QUEUE_LIMIT);
    }

    #[test]
    fn a_busy_queue_stops_paying_for_four_copies() {
        let mut l = link();
        let mut buf = [0u8; 2048];
        for _ in 0..=WINDOW_FRAMES {
            l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
            assert!(l.up(&mut buf, 0).expect("up"));
        }
        // The queue was empty for a window's worth, so those packets carry the configured
        // four. The first one that finds a window's worth already waiting gets one copy:
        // see [`Link::copies_now`] for the measurement behind it.
        assert_eq!(l.queue.front().expect("a queue").copies, l.burst());
        assert_eq!(l.queue.back().expect("a queue").copies, 1);
    }

    #[test]
    fn a_thinned_packet_is_still_counted_once_when_its_one_copy_goes() {
        let mut l = link();
        let mut buf = [0u8; 2048];
        let queued = WINDOW_FRAMES + 8;
        for _ in 0..queued {
            l.tunnel.inbound.push(ipv6_to(&peer().link_local(), 8));
            assert!(l.up(&mut buf, 0).expect("up"));
        }
        let burst = usize::from(l.burst());
        // A time unit at a time, the way the daemon's own timer wakes it.
        let mut now = open_us();
        for _ in 0..5_000 {
            if l.queue.is_empty() {
                break;
            }
            l.flush(now);
            now += TU_US;
        }
        assert!(l.queue.is_empty(), "the queue drained");
        assert_eq!(l.stats.tx_dropped, 0);
        // Every packet went and was counted once. The copy count is read off the queue
        // entry rather than recomputed from the link's state: a packet thinned to one copy
        // is mid-flight when its first copy leaves, and asking `copies_for` there would
        // answer four and count the packet never.
        assert_eq!(l.stats.tx_packets as usize, queued);
        // The first window's worth paid for four copies each; the rest paid for one.
        assert_eq!(
            l.stats.tx_frames as usize,
            WINDOW_FRAMES * burst + (queued - WINDOW_FRAMES)
        );
    }

    #[test]
    fn a_packet_that_implies_no_mac_is_dropped_silently() {
        let mut l = link();
        // A privacy address: link-local, but not a modified EUI-64.
        let mut privacy = [0u8; 16];
        privacy[0] = 0xfe;
        privacy[1] = 0x80;
        privacy[15] = 0x09;
        l.tunnel.inbound.push(ipv6_to(&privacy, 4));
        let mut buf = [0u8; 2048];
        assert!(!l.up(&mut buf, 0).expect("up"), "nothing to send");
        assert!(l.radio.outbound.is_empty());
        assert_eq!(l.stats.tx_packets, 0);
    }

    #[test]
    fn a_non_ipv6_packet_from_the_tunnel_is_ignored() {
        let mut l = link();
        l.tunnel.inbound.push(vec![0x45; 60]);
        let mut buf = [0u8; 2048];
        assert!(!l.up(&mut buf, 0).expect("up"));
        assert!(l.radio.outbound.is_empty());
    }

    #[test]
    fn a_frame_from_the_peer_reaches_the_tunnel() {
        let mut l = link();
        let packet = ipv6_to(&node().addr.link_local(), 12);
        l.radio
            .inbound
            .push(frame::data_frame(peer(), node().addr, 1, 1, &packet, 36));
        let mut buf = [0u8; 2048];
        assert!(l.down(&mut buf, 2_000_000).expect("down"));
        assert_eq!(l.tunnel.outbound[0], packet);
        assert_eq!(l.stats.rx_packets, 1);
        assert_eq!(l.stats.rx_bytes, packet.len() as u64);
    }

    #[test]
    fn a_multicast_frame_is_accepted() {
        let mut l = link();
        let mut group = [0u8; 16];
        group[0] = 0xff;
        group[1] = 0x02;
        group[15] = 0xfb;
        let packet = ipv6_to(&group, 20);
        l.radio
            .inbound
            .push(frame::data_frame(peer(), Mac::MDNS_V6, 1, 1, &packet, 36));
        let mut buf = [0u8; 2048];
        assert!(l.down(&mut buf, 2_000_000).expect("down"));
        assert_eq!(l.tunnel.outbound[0], packet);
    }

    #[test]
    fn an_echo_of_our_own_frame_never_returns_to_the_kernel() {
        let mut l = link();
        let packet = ipv6_to(&peer().link_local(), 8);
        l.radio
            .inbound
            .push(frame::data_frame(node().addr, peer(), 1, 1, &packet, 36));
        let mut buf = [0u8; 2048];
        assert!(!l.down(&mut buf, 2_000_000).expect("down"));
        assert!(l.tunnel.outbound.is_empty());
        assert_eq!(l.stats.rx_echo, 1);
    }

    #[test]
    fn a_conversation_between_two_other_nodes_is_dropped() {
        let mut l = link();
        let other = Mac::parse("02:00:00:00:00:01").expect("valid");
        let packet = ipv6_to(&other.link_local(), 8);
        l.radio
            .inbound
            .push(frame::data_frame(peer(), other, 1, 1, &packet, 36));
        let mut buf = [0u8; 2048];
        assert!(!l.down(&mut buf, 2_000_000).expect("down"));
        assert!(l.tunnel.outbound.is_empty());
        assert_eq!(l.stats.rx_not_ours, 1);
    }

    #[test]
    fn a_malformed_frame_is_counted_not_fatal() {
        let mut l = link();
        l.radio.inbound.push(vec![0u8; 3]);
        let mut buf = [0u8; 2048];
        assert!(!l.down(&mut buf, 2_000_000).expect("down"));
        assert_eq!(l.stats.rx_malformed, 1);
    }

    #[test]
    fn an_empty_radio_is_not_an_error() {
        let mut l = link();
        let mut buf = [0u8; 2048];
        assert!(!l.down(&mut buf, 2_000_000).expect("down"));
        assert!(!l.up(&mut buf, 0).expect("up"));
    }

    /// A presence frame from a node that is not this one, plus the boundary it announces.
    ///
    /// `anchored_us` is the peer's own slot origin, so passing a value a little in the
    /// past is what makes its boundary land somewhere other than ours — which is the
    /// whole condition these tests are about.
    fn peer_frame(mac: Mac, anchored_us: u64, at_us: u64) -> (Vec<u8>, u8) {
        let peer = NodeInfo::master_of(mac, "iPhone", 149);
        let schedule = Schedule::anchored(anchored_us, 149);
        let frame = action::presence(&peer, &schedule, at_us, 1, false, 36);
        let next_tu = action::clock_of(&frame).expect("a clock").0;
        (frame, next_tu)
    }

    #[test]
    fn a_peer_presence_frame_is_followed_onto_its_boundary() {
        let at = 3_000_000u64;
        // The peer's boundary is twenty TU before ours, so adopting it is a visible
        // move rather than a coincidence.
        let (frame, next_tu) = peer_frame(peer(), at - 20 * TU_US, at);
        assert_eq!(next_tu, 44);

        let mut l = Link::new(Mock::new(), Mock::new(), node(), at, 36);
        assert_eq!(l.schedule().next_slot_tu(at), 64, "we start anchored here");

        l.radio.inbound.push(frame);
        let mut buf = [0u8; 2048];
        assert!(!l.down(&mut buf, at).expect("down"));

        assert_eq!(l.peer(), Some(peer()));
        assert_eq!(l.stats().anchored, 1);
        assert_eq!(
            l.schedule().next_slot_tu(at),
            next_tu,
            "our frames now land in the peer's window"
        );
    }

    #[test]
    fn a_weaker_peer_does_not_unseat_us() {
        let at = 3_000_000u64;
        let mut weaker = NodeInfo::master_of(peer(), "Weak", 149);
        weaker.master_metric = 30;
        weaker.self_metric = 30;
        let schedule = Schedule::anchored(at - 20 * TU_US, 149);
        let frame = action::presence(&weaker, &schedule, at, 1, false, 36);
        let mut l = Link::new(Mock::new(), Mock::new(), node(), at, 36);

        l.radio.inbound.push(frame);
        let mut buf = [0u8; 2048];
        l.down(&mut buf, at).expect("down");

        assert_eq!(l.node().master, node().addr);
        assert_eq!(l.node().height, 0);
        assert_eq!(l.stats().anchored, 1, "the clock is a separate decision");
    }

    #[test]
    fn an_iphone_becomes_our_master_and_counter_is_echoed() {
        let at = 3_000_000u64;
        let mut iphone = NodeInfo::master_of(peer(), "iPhone", 149);
        iphone.master_metric = 533;
        iphone.self_metric = 533;
        iphone.master_counter = 50976;
        let schedule = Schedule::anchored(at - 20 * TU_US, 149);
        let frame = action::presence(&iphone, &schedule, at, 1, false, 36);
        let mut l = Link::new(Mock::new(), Mock::new(), node(), at, 36);

        l.radio.inbound.push(frame);
        let mut buf = [0u8; 2048];
        l.down(&mut buf, at).expect("down");

        assert_eq!(l.node().master, peer());
        assert_eq!(l.node().sync_source, peer());
        assert_eq!(l.node().height, 1);
        assert_eq!(l.node().master_metric, 533);
        assert_eq!(l.node().master_counter, 50976);
        assert_eq!(l.stats().anchored, 1);
    }

    #[test]
    fn a_peer_that_outranks_us_becomes_the_master_we_name() {
        let at = 3_000_000u64;
        let root = Mac::parse("02:00:00:00:00:99").expect("valid");
        let mut stronger = NodeInfo::master_of(peer(), "Mac", 149);
        stronger.master = root;
        stronger.master_metric = 1280;
        stronger.self_metric = 1280;
        stronger.master_counter = 4242;
        let schedule = Schedule::anchored(at - 20 * TU_US, 149);
        let frame = action::presence(&stronger, &schedule, at, 1, false, 36);

        let mut l = Link::new(Mock::new(), Mock::new(), node(), at, 36);
        l.radio.inbound.push(frame);
        let mut buf = [0u8; 2048];
        l.down(&mut buf, at).expect("down");

        assert_eq!(l.node().master, root);
        assert_eq!(l.node().sync_source, peer());
        assert_eq!(l.node().height, 1, "one hop further from the root");
        assert_eq!(l.node().master_metric, 1280);
        assert_eq!(l.node().master_counter, 4242);
    }

    #[test]
    fn a_stranger_does_not_move_the_clock() {
        let at = 3_000_000u64;
        let (first, _) = peer_frame(peer(), at - 20 * TU_US, at);
        let mut l = Link::new(Mock::new(), Mock::new(), node(), at, 36);
        l.radio.inbound.push(first);
        let mut buf = [0u8; 2048];
        l.down(&mut buf, at).expect("down");
        let boundary = l.schedule().next_slot_tu(at);
        let anchored = l.stats().anchored;

        // A different sender, announcing a boundary a long way from both.
        let stranger = Mac::parse("02:00:00:00:00:77").expect("valid");
        let (second, next_tu) = peer_frame(stranger, at - 50 * TU_US, at);
        assert_eq!(next_tu, 14, "a reading that would visibly move us");
        l.radio.inbound.push(second);
        l.down(&mut buf, at).expect("down");

        assert_eq!(
            l.peer(),
            Some(peer()),
            "the peer is kept for as long as it is heard"
        );
        assert_eq!(l.schedule().next_slot_tu(at), boundary);
        assert_eq!(l.stats().anchored, anchored);
    }

    #[test]
    fn an_anchor_that_went_silent_is_handed_to_the_peer_that_is_still_there() {
        // The defect this pins: `peer` used to be written once and never cleared, so a
        // phone that re-randomised its AWDL address between sessions left this link
        // following a superframe nobody was on, for the life of the daemon. Measured on
        // this phone, a run that anchored at 03:36 was still naming that address at 09:00
        // while dropping every one of the dozen presence frames per second arriving from
        // the device in the room.
        let at = 3_000_000u64;
        let (frame, _) = peer_frame(peer(), at - 20 * TU_US, at);
        let mut l = Link::new(Mock::new(), Mock::new(), node(), at, 36);
        l.radio.inbound.push(frame);
        let mut buf = [0u8; 2048];
        l.down(&mut buf, at).expect("down");
        assert_eq!(l.peer(), Some(peer()));

        // The address the phone re-randomised to, arriving after the old one has been
        // quiet for longer than a presence cadence can explain.
        let later = at + PEER_SILENCE_US + 1;
        let moved = Mac::parse("52:3e:14:c7:8c:ad").expect("valid");
        let before = l.stats().anchored;
        let (frame, _) = peer_frame(moved, at - 20 * TU_US, later);
        l.radio.inbound.push(frame);
        l.down(&mut buf, later).expect("down");

        assert_eq!(l.peer(), Some(moved), "the anchor moved to the live peer");
        assert_eq!(l.stats().anchor_released, 1, "and said so");
        assert_eq!(
            l.stats().anchored,
            before + 1,
            "the new peer's boundary is followed, which the old anchor could never do"
        );
        assert_eq!(
            l.schedule().peer_map(),
            None,
            "the departed peer's slot map is not obeyed through the change"
        );
    }

    #[test]
    fn a_whole_slot_of_error_is_refused() {
        let at = 3_000_000u64;
        // The peer's boundary is one TU away and ours is a whole slot away. A reading
        // that far out is this loop's own queue rather than the peer's clock, and
        // adopting it would aim a slot off the window for as long as the next sample
        // takes to undo it.
        let (frame, next_tu) = peer_frame(peer(), at - 63 * TU_US, at);
        assert_eq!(next_tu, 1);

        let mut l = Link::new(Mock::new(), Mock::new(), node(), at, 36);
        l.radio.inbound.push(frame);
        let mut buf = [0u8; 2048];
        l.down(&mut buf, at).expect("down");

        assert_eq!(l.peer(), Some(peer()), "the peer is still learned");
        assert_eq!(l.phase_err_tu(), 63, "and the reading is a whole slot");
        assert_eq!(l.stats().anchored, 0, "but the clock is not moved onto it");
        assert_eq!(l.schedule().next_slot_tu(at), 64, "the anchor stayed put");
    }

    #[test]
    fn the_refusal_is_bounded_so_a_clock_can_never_freeze() {
        // Eight readings in a row are refused; the ninth is believed. Without the bound
        // a node whose own clock is wrong would refuse forever and never join.
        let at = 3_000_000u64;
        let mut l = Link::new(Mock::new(), Mock::new(), node(), at, 36);
        let mut buf = [0u8; 2048];
        let mut last = 0u8;
        for i in 0..=ANCHOR_REJECT_LIMIT {
            let (frame, next_tu) = peer_frame(peer(), at - 63 * TU_US, at);
            last = next_tu;
            l.radio.inbound.push(frame);
            l.down(&mut buf, at).expect("down");
            let expected = u64::from(i == ANCHOR_REJECT_LIMIT);
            assert_eq!(l.stats().anchored, expected, "after {} frames", i + 1);
        }
        assert_eq!(
            l.schedule().next_slot_tu(at),
            last,
            "believed on the last one"
        );
    }

    #[test]
    fn data_packets_do_not_reset_anchor_rejects_and_freeze_clock() {
        let at = 3_000_000u64;
        let mut l = Link::new(Mock::new(), Mock::new(), node(), at, 36);
        let mut buf = [0u8; 2048];
        let mut last = 0u8;
        let payload = ipv6_to(&node().addr.link_local(), 64);
        let data = frame::data_frame(peer(), node().addr, 7, 7, &payload, 36);
        for i in 0..=ANCHOR_REJECT_LIMIT {
            let (frame, next_tu) = peer_frame(peer(), at - 63 * TU_US, at);
            last = next_tu;
            l.radio.inbound.push(frame);
            l.down(&mut buf, at).expect("down");
            // Interleaved data packet from the active peer refreshes liveness
            // but must not reset anchor_rejects back to 0.
            l.radio.inbound.push(data.clone());
            l.down(&mut buf, at).expect("data");
            let expected = u64::from(i == ANCHOR_REJECT_LIMIT);
            assert_eq!(l.stats().anchored, expected, "after {} frames", i + 1);
        }
        assert_eq!(l.schedule().next_slot_tu(at), last);
    }

    #[test]
    fn peer_roam_with_new_map_snaps_phase_immediately_without_reject_stall() {
        let t0 = 3_000_000u64;
        let mut l = Link::new(Mock::new(), Mock::new(), node(), t0, 36);
        let mut buf = [0u8; 2048];
        // Establish initial anchor + all-149 peer map.
        for i in 0..3u64 {
            let t = t0 + i * 100_000;
            let (frame, _) = peer_frame(peer(), t0, t);
            l.radio.inbound.push(frame);
            l.down(&mut buf, t).expect("down");
        }
        assert!(l.stats().anchored >= 1);
        assert_eq!(l.stats().maps_adopted, 1);

        // Peer roams to ch 36 (keeps only slots 0 and 8 on ch 149) AND shifts its clock
        // by 3 whole slots after the hold window.
        let mut roamed_map = [36u8; SLOTS];
        roamed_map[0] = 149;
        roamed_map[8] = 149;
        let roamed_origin = t0 + 3 * SLOT_US + 20 * TU_US;
        let mut s = Schedule::anchored(roamed_origin, 149);
        s.announce(roamed_map);
        let mut peer_node = NodeInfo::master_of(peer(), "peer", 149);
        peer_node.self_metric = 100;
        peer_node.master_metric = 100;

        let t_roam = t0 + 2_000_000;
        let mut last_next_tu = 0u8;
        for i in 0..3u64 {
            let t = t_roam + i * 100_000;
            last_next_tu = s.next_slot_tu(t);
            let frame = action::presence(&peer_node, &s, t, i as u16 + 10, false, 36);
            l.radio.inbound.push(frame);
            l.down(&mut buf, t).expect("roam down");
        }
        assert_eq!(
            l.stats().maps_adopted,
            2,
            "new roamed map adopted on 3rd frame"
        );
        assert_eq!(
            l.schedule().next_slot_tu(t_roam + 200_000),
            last_next_tu,
            "clock snapped immediately on map adoption instead of stalling 8 frames"
        );
    }

    #[test]
    fn stranger_data_does_not_open_live_override_for_anchored_peer() {
        let t0 = 3_000_000u64;
        let mut l = Link::new(Mock::new(), Mock::new(), node(), t0, 36);
        let mut buf = [0u8; 2048];
        // Anchor on peer() with only slot 0 on ch 149.
        let mut map = [6u8; SLOTS];
        map[0] = 149;
        let mut ps = Schedule::anchored(t0, 149);
        ps.announce(map);
        let peer_node = NodeInfo::master_of(peer(), "peer", 149);
        for i in 0..3u64 {
            let frame = action::presence(&peer_node, &ps, t0 + i * 1000, i as u16, false, 36);
            l.radio.inbound.push(frame);
            l.down(&mut buf, t0 + i * 1000).expect("down");
        }
        // Inside unowned slot 1, an unrelated third-party Apple device talks to another MAC.
        let in_slot1 = t0 + SLOT_US + 20 * TU_US;
        let stranger = Mac::new([0x12, 0x34, 0x56, 0x78, 0x9a, 0xbc]);
        let other_dst = Mac::new([0x22, 0x33, 0x44, 0x55, 0x66, 0x77]);
        let payload = ipv6_to(&other_dst.link_local(), 64);
        let stranger_frame = frame::data_frame(stranger, other_dst, 1, 1, &payload, 36);
        l.radio.inbound.push(stranger_frame);
        l.down(&mut buf, in_slot1).expect("stranger");
        assert!(
            !l.window_open(in_slot1, false),
            "third-party traffic must not open live_override for our peer"
        );
    }

    #[test]
    fn the_psf_keeps_its_period() {
        let mut l = link();
        let t0 = 1_000_000u64;
        assert!(l.announce(t0).expect("first"));
        assert!(!l.announce(t0 + 1000).expect("too soon"));
        let due = u64::from(PSF_INTERVAL_TU) * TU_US;
        assert!(l.announce(t0 + due).expect("due"));
        assert_eq!(
            l.stats.mif, 1,
            "its mid-slot MIF had come due in the same call"
        );
        let psfs = l
            .radio
            .outbound
            .iter()
            .filter(|f| f[9 + 24 + 6] == action::SUBTYPE_PSF)
            .count();
        assert_eq!(psfs, 2, "a PSF per period, and no more");
    }

    #[test]
    fn every_slot_still_names_the_host_a_minute_in() {
        // A PSF is a clock with no name on it, and AWDL-17 has a peer refuse to treat a
        // sender as a node at all until it has a name for it. So the name cannot be an
        // opening burst: a peer that joins the channel a minute after this node did has
        // to hear it too, or this node spends the rest of the run announcing itself to
        // nobody while every counter here says otherwise.
        let mut l = link();
        let t0 = 1_000_000u64;
        l.announce(t0).expect("first");
        assert_eq!(
            l.radio.outbound[0][9 + 24 + 6],
            action::SUBTYPE_PSF,
            "the first frame on the air is the clock"
        );

        let slot = u64::from(SLOT_TU) * TU_US;
        let mut named = 0usize;
        let mut at = t0;
        while at < t0 + 60_000_000 {
            at += slot / 2;
            if l.announce(at).expect("tick") {
                let last = l.radio.outbound.last().expect("a frame");
                if last[9 + 24 + 6] == action::SUBTYPE_MIF {
                    named += 1;
                }
            }
        }
        assert!(named > 800, "a MIF in every slot of a minute, got {named}");
        assert_eq!(l.stats().mif as usize, named);
    }

    #[test]
    fn presence_due_in_returns_the_earlier_of_the_two() {
        let mut l = link();
        let t0 = 1_000_000u64;
        assert_eq!(l.presence_due_in(t0), 0, "nothing sent yet");
        l.announce(t0).expect("first");
        let slot = u64::from(SLOT_TU) * TU_US;
        assert_eq!(
            l.presence_due_in(t0),
            slot / 2,
            "the mid-slot MIF comes first"
        );
        assert_eq!(l.presence_due_in(t0 + 1000), slot / 2 - 1000);
        assert_eq!(l.presence_due_in(t0 + slot * 8), 0, "saturates");
    }

    /// An idle link must still name a wait, because the daemon sleeps on this number.
    ///
    /// The defect this pins: `send_due_in` answers zero to an empty queue, so a `min` of
    /// the two timers was zero for as long as nothing was queued — and on the device that
    /// showed up as `awdld` holding ~92 % of a core with the link perfectly idle. The
    /// assertion on `send_due_in` is there to say the zero is still real and intended;
    /// it is the composition that has to be right.
    #[test]
    fn an_idle_link_still_has_a_wait_to_name() {
        let mut l = link();
        let t0 = 1_000_000u64;
        l.announce(t0).expect("first");
        let slot = u64::from(SLOT_TU) * TU_US;
        let awake = t0 + slot / 2;
        // The MIF just went out, so nothing is pending and nothing is queued: the queue
        // says zero, the link says half a slot.
        l.announce(awake).expect("mif");
        assert_eq!(l.send_due_in(awake), 0, "the queue is empty");
        assert_eq!(
            l.wake_in(awake),
            l.presence_due_in(awake),
            "an empty queue must not shorten the presence wait"
        );
        assert!(l.wake_in(awake) > 0, "an idle link would spin the poll");
    }

    #[test]
    fn a_refused_frame_is_counted_not_returned() {
        struct Failing;
        impl Radio for Failing {
            fn recv(&mut self, _: &mut [u8]) -> io::Result<Option<usize>> {
                Ok(None)
            }
            fn send(&mut self, _: &[u8]) -> io::Result<()> {
                Err(io::Error::from(io::ErrorKind::BrokenPipe))
            }
        }
        impl Tunnel for Failing {
            fn recv(&mut self, _: &mut [u8]) -> io::Result<Option<usize>> {
                Ok(None)
            }
            fn send(&mut self, _: &[u8]) -> io::Result<()> {
                Ok(())
            }
        }
        let mut l = Link::new(Failing, Failing, node(), 0, 36);
        assert!(!l.announce(0).expect("swallowed"), "not an error");
        assert_eq!(l.stats.tx_errors, 1);
    }

    /// A pure ACK from this node to `dst` with a correct TCP checksum.
    fn checked_ack(dst: Mac, ack_seq: u32, window: u16) -> Vec<u8> {
        let mut pkt = vec![0u8; 60];
        pkt[0] = 0x60;
        pkt[4..6].copy_from_slice(&20u16.to_be_bytes());
        pkt[6] = 6;
        pkt[7] = 64;
        pkt[8..24].copy_from_slice(&node().addr.link_local());
        pkt[24..40].copy_from_slice(&dst.link_local());
        pkt[40..42].copy_from_slice(&8770u16.to_be_bytes());
        pkt[42..44].copy_from_slice(&59861u16.to_be_bytes());
        pkt[44..48].copy_from_slice(&0x1234_5678u32.to_be_bytes());
        pkt[48..52].copy_from_slice(&ack_seq.to_be_bytes());
        pkt[52] = 5 << 4;
        pkt[53] = 0x10;
        pkt[54..56].copy_from_slice(&window.to_be_bytes());
        let sum = tcp_checksum(&pkt);
        pkt[56..58].copy_from_slice(&sum.to_be_bytes());
        pkt
    }

    /// The TCP checksum over the IPv6 pseudo-header, computed from scratch.
    fn tcp_checksum(pkt: &[u8]) -> u16 {
        let tcp_len = pkt.len() - 40;
        let mut words: Vec<u8> = Vec::new();
        words.extend_from_slice(&pkt[8..40]);
        words.extend_from_slice(&(tcp_len as u32).to_be_bytes());
        words.extend_from_slice(&[0, 0, 0, 6]);
        let mut tcp = pkt[40..].to_vec();
        tcp[16] = 0;
        tcp[17] = 0;
        words.extend_from_slice(&tcp);
        if words.len() % 2 == 1 {
            words.push(0);
        }
        let mut sum: u32 = words
            .chunks(2)
            .map(|w| u32::from(u16::from_be_bytes([w[0], w[1]])))
            .sum();
        while sum >> 16 != 0 {
            sum = (sum & 0xffff) + (sum >> 16);
        }
        !(sum as u16)
    }

    fn window_of(pkt: &[u8]) -> u16 {
        u16::from_be_bytes([pkt[54], pkt[55]])
    }

    /// A MacBook associated to an AP on ch 36, as captured 2026-12-14: four slots on
    /// 149, four away, one on 6, three on 149, four away.
    fn mac_on_infra_map() -> [u8; SLOTS] {
        [149, 149, 149, 149, 0, 0, 0, 0, 6, 149, 149, 149, 0, 0, 0, 0]
    }

    #[test]
    fn rewriting_the_window_keeps_the_tcp_checksum_valid() {
        for window in [0u16, 1, 0x7fff, 0xffff] {
            for ack in [0u32, 1, 0xdead_beef, u32::MAX] {
                let mut pkt = checked_ack(peer(), ack, 0x09a0);
                assert!(set_tcp_window(&mut pkt, window));
                assert_eq!(window_of(&pkt), window);
                assert_eq!(
                    u16::from_be_bytes([pkt[56], pkt[57]]),
                    tcp_checksum(&pkt),
                    "window={window:#x} ack={ack:#x}"
                );
            }
        }
        let mut udp = ipv6_to(&peer().link_local(), 40);
        assert!(!set_tcp_window(&mut udp, 0), "not TCP: left alone");
    }

    #[test]
    fn the_peer_departs_at_the_end_of_its_run_and_stays_away_for_the_gap() {
        let mut l = link();
        assert_eq!(
            l.schedule.peer_departure(open_us()),
            None,
            "no believed map: the peer is taken as present everywhere"
        );
        for _ in 0..3 {
            l.schedule.offer_map(mac_on_infra_map(), ANCHOR_US);
        }
        // Slot 0 of a four-slot run: the rest of this slot and three more, then four slots
        // on its AP and one on ch 6.
        assert_eq!(
            l.schedule.peer_departure(open_us()),
            Some((SLOT_US - 30 * TU_US + 3 * SLOT_US, 5 * SLOT_US))
        );
        // Inside the gap: already away.
        assert_eq!(
            l.schedule
                .peer_departure(ANCHOR_US + 5 * SLOT_US + 30 * TU_US),
            None
        );
        // Slot 11, the last of the three-slot run; slots 12–15 away, back at slot 0.
        assert_eq!(
            l.schedule
                .peer_departure(ANCHOR_US + 11 * SLOT_US + 40 * TU_US),
            Some((24 * TU_US, 4 * SLOT_US))
        );
    }

    /// A link anchored on [`peer`] with the MacBook's map believed, parking at `lead` TU,
    /// and bulk data from the peer just received at `rx_at`.
    fn parking_link(lead: u8, rx_at: u64) -> Link<Mock, Mock> {
        parking_link_with(lead, rx_at, mac_on_infra_map())
    }

    fn parking_link_with(lead: u8, rx_at: u64, map: [u8; SLOTS]) -> Link<Mock, Mock> {
        let mut l = single_link();
        l.set_ack_park(lead);
        l.peer = Some(peer());
        for _ in 0..3 {
            l.schedule.offer_map(map, ANCHOR_US);
        }
        l.rx_bulk_us = rx_at;
        l
    }

    fn sent_window(l: &Link<Mock, Mock>, i: usize) -> u16 {
        let f = &l.radio.outbound[i];
        window_of(&f[f.len() - 60..])
    }

    #[test]
    fn acks_close_the_window_before_a_long_absence_and_reopen_it_on_return() {
        let mid = ANCHOR_US + SLOT_US + 30 * TU_US;
        let mut l = parking_link(6, mid - 1_000);
        let mut buf = [0u8; 2048];

        // Mid-run, receiving: the ACK goes out as the kernel wrote it.
        l.tunnel.inbound.push(checked_ack(peer(), 1_000, 0x09a0));
        assert!(l.up(&mut buf, mid).expect("up"));
        assert_eq!(l.flush(mid), 1);
        assert_eq!(sent_window(&l, 0), 0x09a0);

        // TU 44 of the run's last slot (within 16 + 6 TU of the boundary): closed, with an
        // intact checksum.
        let late = ANCHOR_US + 3 * SLOT_US + 44 * TU_US;
        l.rx_bulk_us = late - 1_000;
        l.tunnel.inbound.push(checked_ack(peer(), 2_386, 0x09a0));
        assert!(l.up(&mut buf, late).expect("up"));
        assert_eq!(l.flush(late), 1);
        let closed = &l.radio.outbound[1];
        let closed = &closed[closed.len() - 60..];
        assert_eq!(window_of(closed), 0);
        assert_eq!(
            u16::from_be_bytes([closed[56], closed[57]]),
            tcp_checksum(closed)
        );

        // TU 52: past where ordinary traffic stops (48), a zero-window ACK still goes.
        let later = ANCHOR_US + 3 * SLOT_US + 52 * TU_US;
        l.tunnel.inbound.push(checked_ack(peer(), 3_772, 0x09a0));
        assert!(l.up(&mut buf, later).expect("up"));
        assert_eq!(l.flush(later), 1);
        assert_eq!(sent_window(&l, 2), 0);
        assert_eq!(l.stats.park_acks, 2);

        // Away: nothing sent, no reopen.
        assert_eq!(l.flush(ANCHOR_US + 6 * SLOT_US + 30 * TU_US), 0);
        assert_eq!(l.radio.outbound.len(), 3);

        // The wake deadline points at the reopen, one TU after the return to slot 9.
        let reopen_at = ANCHOR_US + 9 * SLOT_US + TU_US;
        let gap = ANCHOR_US + 8 * SLOT_US + 30 * TU_US;
        assert_eq!(l.reopen_due_us(gap), Some(reopen_at));
        assert!(l.wake_in(gap) <= reopen_at - gap);

        // Back: the newest ACK again, the kernel's window, without waiting the head guard.
        l.flush(reopen_at);
        assert_eq!(l.radio.outbound.len(), 4);
        let reopened = &l.radio.outbound[3];
        let reopened = &reopened[reopened.len() - 60..];
        assert_eq!(window_of(reopened), 0x09a0);
        assert_eq!(
            u32::from_be_bytes([reopened[48], reopened[49], reopened[50], reopened[51]]),
            3_772
        );

        // Not confirmed yet: repeated after the retry interval.
        l.flush(reopen_at + REOPEN_RETRY_US / 2);
        assert_eq!(l.radio.outbound.len(), 4, "not before the interval");
        l.flush(reopen_at + REOPEN_RETRY_US);
        assert_eq!(l.radio.outbound.len(), 5);
        assert_eq!(l.stats.park_reopens, 2);

        // Bulk data from the peer: heard, the park is done.
        l.rx_bulk_us = reopen_at + REOPEN_RETRY_US + 500;
        l.flush(reopen_at + 2 * REOPEN_RETRY_US);
        assert!(l.park.is_none());
        assert_eq!(l.radio.outbound.len(), 5);
        assert!(l.stats.to_string().contains(" park=2/2/0"));
    }

    #[test]
    fn a_peer_heard_inside_its_absence_is_reopened_at_once() {
        let late = ANCHOR_US + 3 * SLOT_US + 44 * TU_US;
        let mut l = parking_link(6, late - 1_000);
        let mut buf = [0u8; 2048];
        l.tunnel.inbound.push(checked_ack(peer(), 2_386, 0x09a0));
        assert!(l.up(&mut buf, late).expect("up"));
        assert_eq!(l.flush(late), 1);
        let departs = ANCHOR_US + 4 * SLOT_US;

        // Its last frames, stamped just past the predicted boundary, are not proof.
        l.note_heard_for_park(peer(), departs + 2_000, true);
        l.flush(departs + 3_000);
        assert_eq!(l.radio.outbound.len(), 1);

        // A frame well inside the absence is: its map was stale, reopen now.
        l.note_heard_for_park(peer(), departs + 40_000, true);
        l.flush(departs + 41_000);
        assert_eq!(l.radio.outbound.len(), 2);
        assert_eq!(sent_window(&l, 1), 0x09a0);

        // Unanswered, it does not use up the reopen due at the predicted return.
        let reopen_at = ANCHOR_US + 9 * SLOT_US + TU_US;
        l.flush(reopen_at);
        assert_eq!(l.radio.outbound.len(), 3);
    }

    #[test]
    fn a_peer_that_stays_past_its_map_is_reopened_and_not_parked_again() {
        let late = ANCHOR_US + 3 * SLOT_US + 44 * TU_US;
        let mut l = parking_link(6, late - 1_000);
        let mut buf = [0u8; 2048];
        l.tunnel.inbound.push(checked_ack(peer(), 2_386, 0x09a0));
        assert!(l.up(&mut buf, late).expect("up"));
        assert_eq!(l.flush(late), 1);
        assert_eq!(sent_window(&l, 0), 0);
        let departs = ANCHOR_US + 4 * SLOT_US;

        // A data frame released into the absence by reorder hold: not yet proof.
        l.note_heard_for_park(peer(), departs + 100_000, false);
        assert_eq!(l.stats.park_mispredicts, 0);
        // Still sending well inside the predicted absence: it never left.
        l.note_heard_for_park(peer(), departs + 160_000, false);
        assert_eq!(l.stats.park_mispredicts, 1);
        l.flush(departs + 161_000);
        assert_eq!(l.radio.outbound.len(), 2, "reopened at once");
        assert_eq!(sent_window(&l, 1), 0x09a0);

        // The next departure of this peer, a whole cycle later, is not parked.
        let next = late + 16 * SLOT_US;
        l.rx_bulk_us = next - 1_000;
        l.tunnel.inbound.push(checked_ack(peer(), 9_000, 0x09a0));
        assert!(l.up(&mut buf, next).expect("up"));
        l.flush(next);
        let last = l.radio.outbound.last().expect("sent");
        assert_eq!(window_of(&last[last.len() - 60..]), 0x09a0);
    }

    #[test]
    fn an_unanswered_reopen_keeps_trying_in_later_runs_until_forgotten() {
        let late = ANCHOR_US + 3 * SLOT_US + 44 * TU_US;
        let mut l = parking_link(6, late - 1_000);
        let mut buf = [0u8; 2048];
        l.tunnel.inbound.push(checked_ack(peer(), 2_386, 0x09a0));
        assert!(l.up(&mut buf, late).expect("up"));
        assert_eq!(l.flush(late), 1);

        // Walk the next two seconds in 1 ms steps. The peer never answers.
        let start = ANCHOR_US + 4 * SLOT_US;
        let mut sent_while_away = 0;
        let mut t = start;
        while t < start + 2_000_000 {
            let before = l.radio.outbound.len();
            l.flush(t);
            if l.radio.outbound.len() > before && !l.schedule.owns_now(t) {
                sent_while_away += 1;
            }
            if l.park.is_some() && !l.schedule.owns_now(t) {
                let due = l.reopen_due_us(t).expect("parked");
                assert!(due > t, "no spin while the peer is away (t={t})");
            }
            t += 1_000;
        }
        assert_eq!(sent_while_away, 0, "never into an absence");
        assert!(l.park.is_some(), "kept until confirmed or forgotten");
        // Three fast copies and slow ones after, in every run the peer is believed here.
        assert!(l.stats.park_reopens > 8, "reopens={}", l.stats.park_reopens);

        // Past the forget deadline: one last copy, then dropped.
        let n = l.radio.outbound.len();
        l.flush(start + PARK_FORGET_US + 1_000);
        assert_eq!(l.radio.outbound.len(), n + 1);
        assert!(l.park.is_none());
    }

    #[test]
    fn a_zero_window_is_never_the_reopen_and_a_later_equal_ack_wins() {
        let late = ANCHOR_US + 3 * SLOT_US + 44 * TU_US;
        let mut l = parking_link(6, late - 1_000);
        let mut buf = [0u8; 2048];
        // The phone's buffer is full at departure: the kernel itself says window 0.
        l.tunnel.inbound.push(checked_ack(peer(), 9_999, 0));
        assert!(l.up(&mut buf, late).expect("up"));
        // Not parked (nothing to close), but a park from a normal ACK just before:
        l.tunnel.inbound.push(checked_ack(peer(), 9_000, 0x09a0));
        assert!(l.up(&mut buf, late).expect("up"));
        l.flush(late);
        assert!(l.park.is_some());

        // While away the kernel's own window-0 ACK is adopted, not a reopen.
        let away = ANCHOR_US + 5 * SLOT_US;
        l.tunnel.inbound.push(checked_ack(peer(), 9_999, 0));
        assert!(l.up(&mut buf, away).expect("up"));
        let reopen_at = ANCHOR_US + 9 * SLOT_US + TU_US;
        let n = l.radio.outbound.len();
        l.flush(reopen_at);
        let zero_reopens = l.radio.outbound[n..]
            .iter()
            .filter(|f| window_of(&f[f.len() - 60..]) == 0)
            .count();
        assert_eq!(zero_reopens, 0, "a zero window is not sent as a reopen");
        assert_eq!(l.stats.park_reopens, 0);

        // The kernel's window update: same acknowledgement, window open. It wins.
        l.tunnel.inbound.push(checked_ack(peer(), 9_999, 0x09a0));
        let upd = reopen_at + 2_000;
        assert!(l.up(&mut buf, upd).expect("up"));
        l.flush(upd + REOPEN_RETRY_US);
        let last = l.radio.outbound.last().expect("sent");
        let last = &last[last.len() - 60..];
        assert_eq!(window_of(last), 0x09a0);
        assert_eq!(
            u32::from_be_bytes([last[48], last[49], last[50], last[51]]),
            9_999
        );
    }

    #[test]
    fn the_reopen_uses_the_newest_ack_and_clears_queued_copies() {
        let late = ANCHOR_US + 3 * SLOT_US + 44 * TU_US;
        let mut l = parking_link(6, late - 1_000);
        l.set_burst(4);
        let mut buf = [0u8; 2048];
        l.tunnel.inbound.push(checked_ack(peer(), 2_386, 0x09a0));
        assert!(l.up(&mut buf, late).expect("up"));
        assert_eq!(l.flush(late), 1);
        assert_eq!(sent_window(&l, 0), 0);

        // While away the kernel acknowledges data that arrived at the very end.
        let away = ANCHOR_US + 5 * SLOT_US;
        l.tunnel.inbound.push(checked_ack(peer(), 9_999, 0x09a0));
        assert!(l.up(&mut buf, away).expect("up"));
        assert!(!l.queue.is_empty());

        let reopen_at = ANCHOR_US + 9 * SLOT_US + TU_US;
        l.flush(reopen_at);
        let last = l.radio.outbound.last().expect("reopen sent");
        let last = &last[last.len() - 60..];
        assert_eq!(
            u32::from_be_bytes([last[48], last[49], last[50], last[51]]),
            9_999,
            "the newer acknowledgement"
        );
        assert_eq!(window_of(last), 0x09a0);
        assert!(
            l.queue.iter().all(|e| e.pure_ack.is_none()),
            "no queued copy left to follow as a duplicate"
        );
    }

    #[test]
    fn short_absences_other_peers_and_idle_links_are_not_parked() {
        let late = ANCHOR_US + 3 * SLOT_US + 44 * TU_US;
        // An iPhone-style map: one ch 6 slot between runs on 149 (65.5 ms away).
        let mut iphone = [149u8; SLOTS];
        iphone[4] = 6;
        type Case = (&'static str, u8, bool, Option<[u8; SLOTS]>, Mac);
        let cases: [Case; 4] = [
            ("off", 0, true, None, peer()),
            ("no bulk receive", 6, false, None, peer()),
            ("short absence", 6, true, Some(iphone), peer()),
            (
                "not the anchor",
                6,
                true,
                None,
                Mac::parse("4a:11:22:33:44:55").expect("valid"),
            ),
        ];
        for (what, lead, bulk, map, dst) in cases {
            let mut l = parking_link_with(
                lead,
                if bulk { late - 1_000 } else { 0 },
                map.unwrap_or_else(mac_on_infra_map),
            );
            let mut buf = [0u8; 2048];
            l.tunnel.inbound.push(checked_ack(dst, 2_386, 0x09a0));
            assert!(l.up(&mut buf, late).expect("up"));
            l.flush(late);
            if let Some(f) = l.radio.outbound.first() {
                assert_eq!(window_of(&f[f.len() - 60..]), 0x09a0, "{what}");
            }
            assert_eq!(l.stats.park_acks, 0, "{what}");
            assert!(l.park.is_none(), "{what}");
        }
    }

    #[test]
    fn newer_pure_tcp_ack_supersedes_older_burst_copies_while_keeping_tail_burst() {
        fn pure_ack(dst_mac: Mac, ack_seq: u32, flags: u8, with_sack: bool) -> Vec<u8> {
            let tcp_len = if with_sack { 32 } else { 20 };
            let mut pkt = vec![0u8; 40 + tcp_len];
            pkt[0] = 0x60;
            pkt[4..6].copy_from_slice(&(tcp_len as u16).to_be_bytes());
            pkt[6] = 6; // TCP
            pkt[7] = 64;
            pkt[8..24].copy_from_slice(&Mac::parse("aa:bb:cc:dd:ee:ff").unwrap().link_local());
            pkt[24..40].copy_from_slice(&dst_mac.link_local());
            // src_port=8770, dst_port=51234
            pkt[40..42].copy_from_slice(&8770u16.to_be_bytes());
            pkt[42..44].copy_from_slice(&51234u16.to_be_bytes());
            pkt[48..52].copy_from_slice(&ack_seq.to_be_bytes());
            pkt[52] = ((tcp_len / 4) as u8) << 4;
            pkt[53] = flags;
            pkt[54..56].copy_from_slice(&4096u16.to_be_bytes());
            if with_sack {
                pkt[60] = 1; // NOP
                pkt[61] = 1; // NOP
                pkt[62] = 5; // SACK
                pkt[63] = 10; // len=10
            }
            pkt
        }

        let peer = Mac::parse("22:50:92:d8:5e:eb").unwrap();
        let a1 = pure_ack(peer, 1000, 0x10, false);
        let a2 = pure_ack(peer, 2386, 0x10, false);
        let sack = pure_ack(peer, 2386, 0x10, true);
        let fin = pure_ack(peer, 3000, 0x11, false);

        let p1 = PureTcpAck::parse(&a1).expect("pure ack");
        let p2 = PureTcpAck::parse(&a2).expect("pure ack");
        let ps = PureTcpAck::parse(&sack).expect("sack ack parsed");
        assert!(!p1.has_sack);
        assert!(ps.has_sack);
        assert!(p2.supersedes(p1));
        assert!(!p1.supersedes(p2));
        assert!(!ps.supersedes(p2), "SACK never drops unsent ACK first copy");
        assert!(
            !ps.supersedes(ps),
            "SACK never drops unsent SACK first copy"
        );
        assert!(
            PureTcpAck::parse(&fin).is_none(),
            "FIN+ACK must not be parsed as pure ACK"
        );

        let mut l = Link::new(Mock::new(), Mock::new(), node(), 0, 36);
        let mut buf = [0u8; 2048];
        // Enqueue ACK #1000, send its 1st of 4 burst copies (3 remain waiting for +16/+32/+48 ms).
        l.tunnel.inbound.push(a1);
        assert_eq!(l.up_step(&mut buf, 10_000).unwrap(), Step::Forwarded);
        assert_eq!(l.flush(10_000), 1);
        assert_eq!(l.queue.len(), 1);
        assert_eq!(l.queue[0].remaining, 3);

        // Enqueue newer ACK #2386: cancels ACK #1000's 3 stale copies, keeps 4 copies for #2386.
        l.tunnel.inbound.push(a2);
        assert_eq!(l.up_step(&mut buf, 12_000).unwrap(), Step::Forwarded);
        assert_eq!(l.queue.len(), 1);
        assert_eq!(l.queue[0].remaining, 4);
        assert_eq!(l.queue[0].pure_ack.unwrap().ack_seq, 2386);

        // Send 1st copy of ACK #2386, then enqueue SACK #2386: evicts ACK #2386's 3 stale
        // repeat copies, and caps the SACK ACK at 2 copies when idle (1 when busy).
        assert_eq!(l.flush(12_000), 1);
        assert_eq!(l.queue[0].remaining, 3);
        l.tunnel.inbound.push(sack.clone());
        assert_eq!(l.up_step(&mut buf, 13_000).unwrap(), Step::Forwarded);
        assert_eq!(l.queue.len(), 1);
        assert_eq!(l.queue[0].copies, 2);
        // Second back-to-back SACK while first SACK is still queued gets 1 copy, keeping both.
        l.tunnel.inbound.push(sack);
        assert_eq!(l.up_step(&mut buf, 13_500).unwrap(), Step::Forwarded);
        assert_eq!(l.queue.len(), 2);
        assert_eq!(l.queue[1].copies, 1);
    }

    #[test]
    fn dms_wraps_ipv6_multicast_into_unicast_80211_frames_for_live_peers() {
        let peer_addr = Mac::parse("f6:89:bd:30:71:69").unwrap();
        let peer_node = NodeInfo::master_of(peer_addr, "iphone", 149);
        let peer_sched = Schedule::anchored(0, 149);
        let mif = action::presence(&peer_node, &peer_sched, 1_000, 1, true, 36);

        let mut l = Link::new(Mock::new(), Mock::new(), node(), 0, 36);
        l.set_dms(true);
        let mut buf = [0u8; 2048];
        l.radio.inbound.push(mif);
        assert_eq!(l.down_step(&mut buf, 1_000).unwrap(), Step::Discarded);

        // Build an IPv6 multicast packet (`ff02::fb`) and send it up through the tunnel.
        let mut mcast = vec![0u8; 48];
        mcast[0] = 0x60;
        mcast[4..6].copy_from_slice(&8u16.to_be_bytes());
        mcast[6] = 17; // UDP
        mcast[7] = 255; // Hop limit 255
        mcast[8..24].copy_from_slice(&node().addr.link_local());
        mcast[24] = 0xff;
        mcast[25] = 0x02;
        mcast[39] = 0xfb;

        l.tunnel.inbound.push(mcast.clone());
        assert_eq!(l.up_step(&mut buf, 10_000).unwrap(), Step::Forwarded);
        assert_eq!(
            l.last_unicast_tx_us(),
            0,
            "DMS discovery must allow idle sleep"
        );
        assert_eq!(
            l.queue.len(),
            2,
            "first DMS packet to a new peer must be preceded by one TCP RST target prime"
        );
        assert_eq!(l.queue[0].dst, peer_addr);
        assert_eq!(l.queue[0].copies, 1);
        assert_eq!(l.queue[0].packet.len(), 60);
        assert_eq!(
            l.queue[0].packet[6], 6,
            "prime packet must be IPv6/TCP so opairshare_target_learn() promotes the peer to dp_tx"
        );
        assert_eq!(
            l.queue[0].packet[53], 0x04,
            "prime packet must be TCP RST so peer silently drops it"
        );
        assert_eq!(
            l.queue[1].dst, peer_addr,
            "802.11 Addr1 must be peer unicast MAC"
        );
        assert!(
            !l.queue[1].group,
            "DMS frame uses unicast window & hardware ACK"
        );
        assert_eq!(
            &l.queue[1].packet[24..40],
            &mcast[24..40],
            "Inner IPv6 destination must stay ff02::fb for RFC 6762 mDNSResponder checks"
        );

        // Second DMS packet to the same peer must NOT emit another TCP RST prime.
        l.queue.clear();
        l.tunnel.inbound.push(mcast.clone());
        assert_eq!(l.up_step(&mut buf, 11_000).unwrap(), Step::Forwarded);
        assert_eq!(l.queue.len(), 1);
        assert_eq!(l.queue[0].dst, peer_addr);
        assert_eq!(&l.queue[0].packet[24..40], &mcast[24..40]);
    }

    #[test]
    fn service_state_increments_nonzero_sui_on_both_edges_and_arms_presence() {
        let mut l = Link::new(Mock::new(), Mock::new(), node(), 10_000, 36);
        assert!(l.announce(10_000).unwrap());
        assert!(l.presence_due_in(10_000) > 0);

        let (on1, sui1) = l.set_service_state(false, 20_000);
        assert!(!on1);
        assert!(sui1 > 0);
        assert_eq!(
            l.presence_due_in(20_000),
            0,
            "PSF+MIF must be armed immediately"
        );

        let (on2, sui2) = l.set_service_state(true, 30_000);
        assert!(on2);
        assert_eq!(sui2, sui1.wrapping_add(1));
    }

    #[test]
    fn bulk_tx_tail_segments_drop_to_one_copy_while_handshakes_keep_burst() {
        fn tcp_seg(dst_mac: Mac, flags: u8, data_len: usize) -> Vec<u8> {
            let tcp_len = 20 + data_len;
            let mut pkt = vec![0u8; 40 + tcp_len];
            pkt[0] = 0x60;
            pkt[4..6].copy_from_slice(&(tcp_len as u16).to_be_bytes());
            pkt[6] = 6; // TCP
            pkt[7] = 64;
            pkt[8..24].copy_from_slice(&node().addr.link_local());
            pkt[24..40].copy_from_slice(&dst_mac.link_local());
            pkt[40..42].copy_from_slice(&51234u16.to_be_bytes());
            pkt[42..44].copy_from_slice(&8770u16.to_be_bytes());
            pkt[52] = 5 << 4; // 20-byte TCP header
            pkt[53] = flags;
            pkt
        }

        let target = peer();
        let mut l = Link::new(Mock::new(), Mock::new(), node(), 0, 36);
        let mut buf = [0u8; 2048];

        // 1. Before bulk streaming (e.g. /Discover 281 B): keeps full 4× burst, bulk_data=false.
        l.tunnel.inbound.push(tcp_seg(target, 0x18, 221));
        assert_eq!(l.up_step(&mut buf, 10_000).unwrap(), Step::Forwarded);
        assert_eq!(l.queue[0].copies, AW_BURST);
        assert!(!l.queue[0].bulk_data);
        l.queue.clear();

        // 2. Ramp up TX_BULK_STREAK_MIN full-size segments (simulating /Upload start).
        for i in 0..TX_BULK_STREAK_MIN {
            l.tunnel.inbound.push(tcp_seg(target, 0x10, 1400));
            assert_eq!(
                l.up_step(&mut buf, 20_000 + u64::from(i) * 100).unwrap(),
                Step::Forwarded
            );
        }
        l.queue.clear();

        // 3. Small established TCP tail segment during bulk TX: 1 copy and bulk_data=true.
        l.tunnel.inbound.push(tcp_seg(target, 0x18, 43));
        assert_eq!(l.up_step(&mut buf, 30_000).unwrap(), Step::Forwarded);
        assert_eq!(l.queue[0].copies, 1);
        assert!(l.queue[0].bulk_data);
        l.queue.clear();

        // 4. FIN+ACK during bulk TX still keeps 4× burst redundancy.
        l.tunnel.inbound.push(tcp_seg(target, 0x11, 10));
        assert_eq!(l.up_step(&mut buf, 30_100).unwrap(), Step::Forwarded);
        assert_eq!(l.queue[0].copies, AW_BURST);
        assert!(!l.queue[0].bulk_data);
        l.queue.clear();

        // 5. After idle past TX_BULK_HOLD_US, small TCP segments revert to 4× handshake burst.
        l.tunnel.inbound.push(tcp_seg(target, 0x18, 221));
        assert_eq!(
            l.up_step(&mut buf, 30_000 + TX_BULK_HOLD_US + 1).unwrap(),
            Step::Forwarded
        );
        assert_eq!(l.queue[0].copies, AW_BURST);
        assert!(!l.queue[0].bulk_data);
    }

    #[test]
    fn off_channel_tail_guard_gates_bulk_data_without_stalling_pure_acks() {
        let mut l = link();
        let mut map = [149u8; SLOTS];
        map[8] = 6;
        for _ in 0..3 {
            l.schedule.offer_map(map, ANCHOR_US);
        }
        // Slot 7 TU 48 sits between OFF_CHAN_LAST_TU (40) and WINDOW_LAST_TU (56):
        // bulk TX stops early to drain hardware TQM, while pure ACKs / control still send.
        let slot7_tu48 = ANCHOR_US + 7 * SLOT_US + 48 * TU_US;
        assert!(
            !l.window_open_for(slot7_tu48, false, true),
            "bulk TX must stop at OFF_CHAN_LAST_TU before ch 6"
        );
        assert!(
            l.window_open_for(slot7_tu48, false, false),
            "pure TCP ACKs must stay open up to WINDOW_LAST_TU before ch 6"
        );
    }

    #[test]
    fn sparse_discovery_announces_four_social_slots_and_reduces_mifs() {
        let mut l = link();
        assert!(!l.is_sparse_discovery());
        assert!(l.set_sparse_discovery(true, ANCHOR_US));
        assert_eq!(
            l.schedule().slots(),
            &[149, 0, 149, 0, 0, 0, 0, 0, 149, 0, 149, 0, 0, 0, 0, 0]
        );
        // Step through one full 16-slot superframe: only the 4 active social slots send MIFs.
        let mut t = ANCHOR_US;
        let end = ANCHOR_US + 16 * SLOT_US;
        while t < end {
            l.announce(t).unwrap();
            t += 8 * TU_US;
        }
        assert!(
            l.stats().mif <= 5,
            "sparse discovery should emit ~4 MIFs/superframe, got {}",
            l.stats().mif
        );
        // Promoting back to full mode restores all 16 slots and arms immediate PSF+MIF.
        assert!(l.set_sparse_discovery(false, end));
        assert_eq!(l.schedule().slots(), &[149; SLOTS]);
        let before_mif = l.stats().mif;
        l.announce(end).unwrap();
        assert!(l.stats().mif > before_mif);
    }

    #[test]
    fn sparse_discovery_overlaps_apple_5ghz_social_slots_and_never_deadlocks() {
        // Real iPhone initial discovery map: ch 6 on slots 0/8, ch 149 on slots 2/10.
        let mut l = link();
        let apple_disc: [u8; SLOTS] = [6, 0, 149, 0, 0, 0, 0, 0, 6, 0, 149, 0, 0, 0, 0, 0];
        for _ in 0..3 {
            l.schedule.offer_map(apple_disc, ANCHOR_US);
        }
        assert!(l.set_sparse_discovery(true, ANCHOR_US));
        // Slot 2 and slot 10 must both be owned (non-zero overlap with Apple's 5 GHz discovery).
        assert!(l.schedule().owns_now(ANCHOR_US + 2 * SLOT_US + 16 * TU_US));
        assert!(l.schedule().owns_now(ANCHOR_US + 10 * SLOT_US + 16 * TU_US));

        // Even against a hypothetical peer using non-standard slots (e.g. 4 & 12 only),
        // sparse mode automatically unions those slots so owns_now() never deadlocks.
        let mut l2 = link();
        let custom: [u8; SLOTS] = [6, 0, 0, 0, 149, 0, 0, 0, 6, 0, 0, 0, 149, 0, 0, 0];
        for _ in 0..3 {
            l2.schedule.offer_map(custom, ANCHOR_US);
        }
        assert!(l2.set_sparse_discovery(true, ANCHOR_US));
        assert!(l2.schedule().owns_now(ANCHOR_US + 4 * SLOT_US + 16 * TU_US));
        assert!(l2
            .schedule()
            .owns_now(ANCHOR_US + 12 * SLOT_US + 16 * TU_US));
    }

    /// Replace the minimal 9-byte TX radiotap header on `frame` with a 12-byte radiotap
    /// header carrying an IEEE80211_RADIOTAP_CHANNEL frequency in MHz.
    fn with_radiotap_freq(frame: &[u8], freq_mhz: u16) -> Vec<u8> {
        let mut out = Vec::with_capacity(12 + frame.len() - frame::RADIOTAP_LEN);
        out.extend_from_slice(&[0, 0]); // version, pad
        out.extend_from_slice(&12u16.to_le_bytes()); // length
        out.extend_from_slice(&(1u32 << 3).to_le_bytes()); // CHANNEL present
        out.extend_from_slice(&freq_mhz.to_le_bytes());
        out.extend_from_slice(&0x0140u16.to_le_bytes()); // OFDM + 5 GHz
        out.extend_from_slice(&frame[frame::RADIOTAP_LEN..]);
        out
    }

    #[test]
    fn bulk_data_does_not_use_live_override_in_explicit_off_channel_slot_on_seven_slot_map() {
        // Real MacBook Air associated to a 5 GHz ch 36 AP: 7/16 slots on ch 149, 8/16 on
        // ch 36, 1/16 on ch 6. Bulk TCP data must never use `live_override` to blast into an
        // explicit off-channel slot even though `peer_owned_slots() == 7 < 8`.
        let mut l = single_link();
        let map = [
            149, 149, 149, 149, 36, 36, 36, 36, 6, 149, 149, 149, 36, 36, 36, 36,
        ];
        for _ in 0..3 {
            l.schedule.offer_map(map, ANCHOR_US);
        }
        let in_ch36 = ANCHOR_US + 5 * SLOT_US + 30 * TU_US;
        let payload = ipv6_to(&node().addr.link_local(), 64);
        let raw_data = frame::data_frame(peer(), node().addr, 7, 7, &payload, 36);
        let on_ch149 = with_radiotap_freq(&raw_data, 5745);
        l.radio.inbound.push(on_ch149);
        let mut buf = [0u8; 2048];
        assert!(l.down(&mut buf, in_ch36).expect("down"));

        let after = in_ch36 + TU_US;
        assert!(
            !l.window_open_for(after, false, true),
            "bulk data must stay gated during explicit ch 36 slot"
        );
        assert!(
            l.window_open_for(after, false, false),
            "small ACK/control frames keep existing live_override behavior"
        );
    }

    #[test]
    fn off_channel_rx_frames_do_not_pollute_clock_live_override_or_park() {
        let mut l = single_link();
        l.set_ack_park(6);
        let map = [
            149, 149, 149, 149, 36, 36, 36, 36, 6, 149, 149, 149, 36, 36, 36, 36,
        ];
        let mut ps = Schedule::anchored(ANCHOR_US, 149);
        ps.announce(map);
        let pnode = NodeInfo::master_of(peer(), "mac", 149);
        let mut buf = [0u8; 2048];

        // Anchor cleanly on ch 149 and adopt the 7-slot map.
        for i in 0..3u64 {
            let t = ANCHOR_US + i * 2_000;
            let raw = action::presence(&pnode, &ps, t, i as u16, false, 36);
            l.radio.inbound.push(with_radiotap_freq(&raw, 5745));
            l.down(&mut buf, t).expect("on-channel anchor");
        }
        assert_eq!(l.stats.anchored, 3);
        let anchored_before = l.stats.anchored;
        let next_before = l.schedule.next_slot_tu(ANCHOR_US + 10_000);

        // Simulate receiving a bulk packet right before slot 3 ends so ACK parking arms.
        let late = ANCHOR_US + 3 * SLOT_US + 44 * TU_US;
        l.rx_bulk_us = late - 1_000;
        l.tunnel.inbound.push(checked_ack(peer(), 2_386, 0x09a0));
        assert!(l.up(&mut buf, late).expect("up"));
        assert_eq!(l.flush(late), 1);
        assert_eq!(l.stats.park_acks, 1);

        // Inside the predicted ch 36 absence (slot 5), MCC briefly hops to 5180 MHz and
        // overhears a delayed PSF (+20 TU phase skew) plus a data frame stamped 5180 MHz.
        let in_ch36 = ANCHOR_US + 5 * SLOT_US + 30 * TU_US;
        let skewed_psf = action::presence(&pnode, &ps, in_ch36 + 20 * TU_US, 9, false, 36);
        l.radio.inbound.push(with_radiotap_freq(&skewed_psf, 5180));
        l.down(&mut buf, in_ch36).expect("off-channel psf");

        let payload = ipv6_to(&node().addr.link_local(), 64);
        let raw_data = frame::data_frame(peer(), node().addr, 10, 10, &payload, 36);
        let off_data = with_radiotap_freq(&raw_data, 5180);
        l.radio.inbound.push(off_data);
        assert!(l.down(&mut buf, in_ch36 + 1_000).expect("off-channel data"));

        // Diagnostics still see 5180 MHz, while clock anchor, live_override, and park
        // mispredict counters stay completely unpolluted.
        assert_eq!(l.phy_mhz(), Some(5180));
        assert_eq!(l.stats.anchored, anchored_before);
        assert_eq!(l.schedule.next_slot_tu(ANCHOR_US + 10_000), next_before);
        assert!(!l.peer_live(in_ch36 + 2_000));
        assert_eq!(l.stats.park_mispredicts, 0);
    }
}
