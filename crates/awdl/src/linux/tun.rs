//! The tunnel the kernel's IPv6 stack sees as a network interface.
//!
//! # Why a tunnel and not the vif
//!
//! The obvious thing is to let the kernel use `wonder0` directly: it is a real interface,
//! it has a link-local address, and a `ServerSocket` binds to it without help. That was
//! tried, and the discovery test that followed proved it wrong in a way that is easy to
//! miss — the request was answered, the answer was two hundred bytes on `wonder0`, and not
//! one frame left the radio, because `wonder0` is a mac80211 vif and the AWDL path this
//! project drives does not go through mac80211's transmit at all.
//!
//! So the interface the kernel uses has to be one whose every packet this process can see.
//! That is a TUN device: writing to the descriptor is the only way a packet reaches it, so
//! a packet that is written is a packet that gets framed and transmitted, and nothing is
//! silently handled by a stack that assumes a distribution system.
//!
//! # `IFF_VNET_HDR` + `TUN_F_TSO6`
//!
//! When the kernel supports `IFF_VNET_HDR` + `TUNSETOFFLOAD(TUN_F_CSUM | TUN_F_TSO6)`,
//! Linux hands us up to 64 KiB IPv6/TCP super-packets per `read()` syscall (~46x fewer
//! syscalls and sk_buff transitions at 80+ MB/s). [`TunDevice`] segments each GSO
//! super-packet in userspace into exact MSS-sized IPv6/TCP packets with valid RFC 8200
//! checksums using a zero-allocation cursor, so the over-the-air wire format (1458 B MTU)
//! is 100% unchanged. If `IFF_VNET_HDR` is unavailable, it falls back cleanly to plain
//! `IFF_TUN | IFF_NO_PI`.

use std::ffi::CString;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::os::raw::{c_char, c_int, c_uint, c_void};

use crate::link::Tunnel;

const IFF_VNET_HDR: c_int = 0x4000;
const TUNSETOFFLOAD: libc::c_ulong = 0x4004_54d0;
const TUN_F_CSUM: c_uint = 0x01;
const TUN_F_TSO6: c_uint = 0x04;

const VNET_HDR_LEN: usize = 10;
const VNET_F_NEEDS_CSUM: u8 = 1;
const VNET_GSO_NONE: u8 = 0;
const VNET_GSO_TCPV6: u8 = 4;

const VNET_BUF_CAP: usize = VNET_HDR_LEN + 65536 + 64;

/// Active userspace GSO segmentation state over `TunDevice::vnet_buf`.
struct GsoState {
    active: bool,
    ip_hdr_len: usize,
    hdr_len: usize,
    mss: usize,
    payload_start: usize,
    payload_pos: usize,
    payload_end: usize,
    seq: u32,
}

impl Default for GsoState {
    fn default() -> Self {
        Self {
            active: false,
            ip_hdr_len: 0,
            hdr_len: 0,
            mss: 0,
            payload_start: 0,
            payload_pos: 0,
            payload_end: 0,
            seq: 0,
        }
    }
}

/// A TUN interface with its descriptor.
pub struct TunDevice {
    fd: OwnedFd,
    name: String,
    vnet_hdr: bool,
    vnet_buf: Vec<u8>,
    gso: GsoState,
}

impl TunDevice {
    /// Create (or attach to) the TUN interface called `name`.
    ///
    /// Requires `CAP_NET_ADMIN`. Android puts the device node at `/dev/tun`; a desktop
    /// kernel puts it at `/dev/net/tun`, and both are tried so the binary is runnable on
    /// either without a flag.
    pub fn open(name: &str) -> io::Result<Self> {
        let mut last = None;
        for path in ["/dev/tun", "/dev/net/tun"] {
            match Self::open_at(path, name) {
                Ok(device) => return Ok(device),
                Err(err) => last = Some(err),
            }
        }
        Err(last.unwrap_or_else(|| io::Error::new(io::ErrorKind::NotFound, "no TUN device node")))
    }

    fn open_at(path: &str, name: &str) -> io::Result<Self> {
        let path_c = CString::new(path)
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "path has a NUL"))?;
        // SAFETY: `path_c` is a live NUL-terminated string, and the flags are the
        // documented ones for a non-blocking descriptor that survives an exec.
        let fd = unsafe {
            libc::open(
                path_c.as_ptr(),
                libc::O_RDWR | libc::O_NONBLOCK | libc::O_CLOEXEC,
            )
        };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: `fd` is a freshly opened descriptor that nothing else owns.
        let fd = unsafe { OwnedFd::from_raw_fd(fd) };

        if name.len() >= libc::IFNAMSIZ {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!(
                    "interface name {name} is longer than {}",
                    libc::IFNAMSIZ - 1
                ),
            ));
        }

        // Try enabling IFF_VNET_HDR + TSO6 first; fall back cleanly to plain IFF_NO_PI.
        let mut req: libc::ifreq = unsafe { std::mem::zeroed() };
        for (slot, byte) in req.ifr_name.iter_mut().zip(name.as_bytes()) {
            *slot = *byte as c_char;
        }
        req.ifr_ifru.ifru_flags = (libc::IFF_TUN | libc::IFF_NO_PI | IFF_VNET_HDR) as libc::c_short;
        let rc = unsafe { libc::ioctl(fd.as_raw_fd(), libc::TUNSETIFF as _, &mut req) };
        let vnet_hdr = if rc == 0 {
            let offload = (TUN_F_CSUM | TUN_F_TSO6) as libc::c_ulong;
            let _ = unsafe { libc::ioctl(fd.as_raw_fd(), TUNSETOFFLOAD as _, offload) };
            true
        } else {
            let mut req_plain: libc::ifreq = unsafe { std::mem::zeroed() };
            for (slot, byte) in req_plain.ifr_name.iter_mut().zip(name.as_bytes()) {
                *slot = *byte as c_char;
            }
            req_plain.ifr_ifru.ifru_flags = (libc::IFF_TUN | libc::IFF_NO_PI) as libc::c_short;
            let rc2 = unsafe { libc::ioctl(fd.as_raw_fd(), libc::TUNSETIFF as _, &mut req_plain) };
            if rc2 < 0 {
                return Err(io::Error::last_os_error());
            }
            false
        };

        Ok(TunDevice {
            fd,
            name: name.to_string(),
            vnet_hdr,
            vnet_buf: if vnet_hdr {
                vec![0u8; VNET_BUF_CAP]
            } else {
                Vec::new()
            },
            gso: GsoState::default(),
        })
    }

    /// The interface name the kernel gave it.
    pub fn name(&self) -> &str {
        &self.name
    }

    /// Whether `IFF_VNET_HDR` + `TUN_F_TSO6` userspace GSO is active on this TUN fd.
    pub fn vnet_hdr(&self) -> bool {
        self.vnet_hdr
    }

    /// The descriptor, for a caller that has to poll it alongside the radio's.
    pub fn fd(&self) -> RawFd {
        self.fd.as_raw_fd()
    }

    fn emit_next_gso_segment(&mut self, buf: &mut [u8]) -> Option<usize> {
        emit_gso_segment(&self.vnet_buf, &mut self.gso, buf)
    }
}

/// Fold a 32-bit one's-complement sum into a 16-bit checksum word (un-inverted).
#[inline]
fn fold_checksum(mut sum: u32) -> u16 {
    while (sum >> 16) != 0 {
        sum = (sum & 0xffff) + (sum >> 16);
    }
    sum as u16
}

/// Accumulate big-endian 16-bit words from `data` into a 32-bit one's-complement sum.
#[inline]
fn checksum_add(mut sum: u32, data: &[u8]) -> u32 {
    let mut chunks = data.chunks_exact(2);
    for chunk in &mut chunks {
        sum += u32::from(u16::from_be_bytes([chunk[0], chunk[1]]));
    }
    if let Some(&rem) = chunks.remainder().first() {
        sum += u32::from(rem) << 8;
    }
    sum
}

/// Compute and write the full RFC 8200 IPv6 TCP checksum for `pkt` whose TCP header
/// starts at `ip_hdr_len`.
#[inline]
fn fill_ipv6_tcp_checksum(pkt: &mut [u8], ip_hdr_len: usize) {
    let tcp_len = pkt.len() - ip_hdr_len;
    pkt[ip_hdr_len + 16] = 0;
    pkt[ip_hdr_len + 17] = 0;

    // IPv6 pseudo-header: src(16) + dst(16) + upper-layer length(4) + next-header(6 = TCP)
    let mut sum: u32 = 0;
    sum = checksum_add(sum, &pkt[8..40]);
    sum += (tcp_len as u32) >> 16;
    sum += (tcp_len as u32) & 0xffff;
    sum += 6; // IPPROTO_TCP
    sum = checksum_add(sum, &pkt[ip_hdr_len..]);

    let csum = !fold_checksum(sum);
    let bytes = csum.to_be_bytes();
    pkt[ip_hdr_len + 16] = bytes[0];
    pkt[ip_hdr_len + 17] = bytes[1];
}

/// Complete Linux `VIRTIO_NET_HDR_F_NEEDS_CSUM` partial checksum in-place.
#[inline]
fn complete_partial_checksum(pkt: &mut [u8], csum_start: usize, csum_offset: usize) {
    let csum_pos = csum_start.saturating_add(csum_offset);
    if csum_start >= pkt.len() || csum_pos + 2 > pkt.len() {
        return;
    }
    // Linux pre-populates `pkt[csum_pos..csum_pos+2]` with the un-inverted 1's-complement
    // pseudo-header sum, so summing `pkt[csum_start..]` and inverting yields the final sum.
    let sum = checksum_add(0, &pkt[csum_start..]);
    let mut csum = !fold_checksum(sum);
    // For UDP over IPv6 (next_header == 17, csum_offset == 6), 0x0000 must be transmitted as 0xffff.
    if csum == 0 && csum_offset == 6 && pkt.len() >= 7 && pkt[6] == 17 {
        csum = 0xffff;
    }
    let bytes = csum.to_be_bytes();
    pkt[csum_pos] = bytes[0];
    pkt[csum_pos + 1] = bytes[1];
}

/// Emit the next MSS-sized IPv6/TCP segment from `vnet_buf` according to `gso`.
fn emit_gso_segment(vnet_buf: &[u8], gso: &mut GsoState, buf: &mut [u8]) -> Option<usize> {
    if !gso.active {
        return None;
    }
    let rem = gso.payload_end.saturating_sub(gso.payload_pos);
    let chunk = rem.min(gso.mss);
    let seg_len = gso.hdr_len + chunk;
    if seg_len > buf.len() {
        gso.active = false;
        return None;
    }
    let is_first = gso.payload_pos == gso.payload_start;
    let is_last = gso.payload_pos + chunk >= gso.payload_end;

    buf[..gso.hdr_len].copy_from_slice(&vnet_buf[VNET_HDR_LEN..VNET_HDR_LEN + gso.hdr_len]);
    buf[gso.hdr_len..seg_len].copy_from_slice(&vnet_buf[gso.payload_pos..gso.payload_pos + chunk]);

    // Update IPv6 Payload Length (bytes after the 40-byte fixed IPv6 header).
    let ipv6_payload_len = (seg_len - 40) as u16;
    let plen_bytes = ipv6_payload_len.to_be_bytes();
    buf[4] = plen_bytes[0];
    buf[5] = plen_bytes[1];

    // Update TCP sequence number.
    let seq_bytes = gso.seq.to_be_bytes();
    buf[gso.ip_hdr_len + 4..gso.ip_hdr_len + 8].copy_from_slice(&seq_bytes);

    // Clear FIN (0x01) and PSH (0x08) on non-final segments; clear CWR (0x80) after first.
    if !is_last {
        buf[gso.ip_hdr_len + 13] &= !(0x01 | 0x08);
    }
    if !is_first {
        buf[gso.ip_hdr_len + 13] &= !0x80;
    }

    fill_ipv6_tcp_checksum(&mut buf[..seg_len], gso.ip_hdr_len);

    gso.payload_pos += chunk;
    gso.seq = gso.seq.wrapping_add(chunk as u32);
    if is_last {
        gso.active = false;
    }
    Some(seg_len)
}

/// Process a freshly read `vnet_buf[..n]` (10-byte virtio_net_hdr + IP packet) into `buf`,
/// activating `gso` if the packet is a multi-segment IPv6 TCP GSO super-packet.
fn process_vnet_read(
    vnet_buf: &[u8],
    n: usize,
    gso: &mut GsoState,
    buf: &mut [u8],
) -> Option<usize> {
    if n <= VNET_HDR_LEN {
        return None;
    }
    let flags = vnet_buf[0];
    let gso_type = vnet_buf[1] & 0x7f; // strip VIRTIO_NET_HDR_GSO_ECN (0x80)
    let gso_size = u16::from_le_bytes([vnet_buf[4], vnet_buf[5]]) as usize;
    let csum_start = u16::from_le_bytes([vnet_buf[6], vnet_buf[7]]) as usize;
    let csum_offset = u16::from_le_bytes([vnet_buf[8], vnet_buf[9]]) as usize;

    let pkt = &vnet_buf[VNET_HDR_LEN..n];
    if gso_type == VNET_GSO_TCPV6 && gso_size > 0 && pkt.len() >= 60 && (pkt[0] >> 4) == 6 {
        let ip_hdr_len = if csum_start >= 40 && csum_start + 20 <= pkt.len() {
            csum_start
        } else {
            40
        };
        let tcp_doff = ((pkt[ip_hdr_len + 12] >> 4) as usize) * 4;
        if tcp_doff >= 20 && ip_hdr_len + tcp_doff <= pkt.len() {
            let hdr_len = ip_hdr_len + tcp_doff;
            let payload_len = pkt.len() - hdr_len;
            if payload_len > gso_size {
                let seq = u32::from_be_bytes([
                    pkt[ip_hdr_len + 4],
                    pkt[ip_hdr_len + 5],
                    pkt[ip_hdr_len + 6],
                    pkt[ip_hdr_len + 7],
                ]);
                *gso = GsoState {
                    active: true,
                    ip_hdr_len,
                    hdr_len,
                    mss: gso_size,
                    payload_start: VNET_HDR_LEN + hdr_len,
                    payload_pos: VNET_HDR_LEN + hdr_len,
                    payload_end: n,
                    seq,
                };
                return emit_gso_segment(vnet_buf, gso, buf);
            }
        }
    }

    let copy_len = pkt.len().min(buf.len());
    buf[..copy_len].copy_from_slice(&pkt[..copy_len]);
    if (flags & VNET_F_NEEDS_CSUM) != 0 && copy_len == pkt.len() {
        if gso_type == VNET_GSO_NONE || gso_type == VNET_GSO_TCPV6 {
            complete_partial_checksum(&mut buf[..copy_len], csum_start, csum_offset);
        }
    }
    Some(copy_len)
}

impl Tunnel for TunDevice {
    fn has_buffered_tx(&self) -> bool {
        self.gso.active
    }

    fn recv(&mut self, buf: &mut [u8]) -> io::Result<Option<usize>> {
        if !self.vnet_hdr {
            // SAFETY: `buf` is a live mutable slice and the length passed is its own.
            let n = unsafe {
                libc::read(
                    self.fd.as_raw_fd(),
                    buf.as_mut_ptr() as *mut c_void,
                    buf.len(),
                )
            };
            if n < 0 {
                let err = io::Error::last_os_error();
                return match err.kind() {
                    io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted => Ok(None),
                    _ => Err(err),
                };
            }
            return Ok(Some(n as usize));
        }

        if let Some(len) = self.emit_next_gso_segment(buf) {
            return Ok(Some(len));
        }

        // SAFETY: `vnet_buf` is a live mutable buffer sized for 10B virtio_net_hdr + 64 KiB GSO.
        let n = unsafe {
            libc::read(
                self.fd.as_raw_fd(),
                self.vnet_buf.as_mut_ptr() as *mut c_void,
                self.vnet_buf.len(),
            )
        };
        if n < 0 {
            let err = io::Error::last_os_error();
            return match err.kind() {
                io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted => Ok(None),
                _ => Err(err),
            };
        }
        Ok(process_vnet_read(
            &self.vnet_buf,
            n as usize,
            &mut self.gso,
            buf,
        ))
    }

    fn send(&mut self, packet: &[u8]) -> io::Result<()> {
        if !self.vnet_hdr {
            // SAFETY: `packet` is a live slice and the length passed is its own.
            let n = unsafe {
                libc::write(
                    self.fd.as_raw_fd(),
                    packet.as_ptr() as *const c_void,
                    packet.len(),
                )
            };
            if n < 0 {
                return Err(io::Error::last_os_error());
            }
            if (n as usize) != packet.len() {
                return Err(io::Error::new(
                    io::ErrorKind::WriteZero,
                    format!("wrote {n} of {} bytes", packet.len()),
                ));
            }
            return Ok(());
        }

        let hdr = [0u8; VNET_HDR_LEN];
        let iovs = [
            libc::iovec {
                iov_base: hdr.as_ptr() as *mut c_void,
                iov_len: hdr.len(),
            },
            libc::iovec {
                iov_base: packet.as_ptr() as *mut c_void,
                iov_len: packet.len(),
            },
        ];
        // SAFETY: both iovecs point to live stack/slice memory for the duration of `writev`.
        let n = unsafe { libc::writev(self.fd.as_raw_fd(), iovs.as_ptr(), 2) };
        if n < 0 {
            return Err(io::Error::last_os_error());
        }
        let want = VNET_HDR_LEN + packet.len();
        if (n as usize) != want {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                format!("wrote {n} of {want} bytes"),
            ));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn verify_ipv6_tcp_checksum(pkt: &[u8]) -> u16 {
        let tcp_len = pkt.len() - 40;
        let mut sum: u32 = 0;
        sum = checksum_add(sum, &pkt[8..40]);
        sum += tcp_len as u32;
        sum += 6;
        sum = checksum_add(sum, &pkt[40..]);
        !fold_checksum(sum)
    }

    #[test]
    fn gso_tcpv6_segments_superpacket_with_valid_checksums_and_flags() {
        let mss = 1386usize;
        let total_payload = mss * 3 + 500; // 4 segments
        let tcp_hdr_len = 32usize; // 20B base + 12B timestamps option
        let hdr_len = 40 + tcp_hdr_len;
        let mut vnet = vec![0u8; VNET_HDR_LEN + hdr_len + total_payload];

        // virtio_net_hdr
        vnet[0] = VNET_F_NEEDS_CSUM;
        vnet[1] = VNET_GSO_TCPV6;
        vnet[4..6].copy_from_slice(&(mss as u16).to_le_bytes());
        vnet[6..8].copy_from_slice(&40u16.to_le_bytes());
        vnet[8..10].copy_from_slice(&16u16.to_le_bytes());

        // IPv6 header
        let pkt = &mut vnet[VNET_HDR_LEN..];
        pkt[0] = 0x60;
        pkt[6] = 6; // TCP
        pkt[7] = 64;
        pkt[8..24].copy_from_slice(&[0xfe, 0x80, 0, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8]);
        pkt[24..40].copy_from_slice(&[0xfe, 0x80, 0, 0, 0, 0, 0, 0, 9, 10, 11, 12, 13, 14, 15, 16]);

        // TCP header
        let base_seq: u32 = 0x1000_0000;
        pkt[40..42].copy_from_slice(&443u16.to_be_bytes());
        pkt[42..44].copy_from_slice(&55555u16.to_be_bytes());
        pkt[44..48].copy_from_slice(&base_seq.to_be_bytes());
        pkt[52] = ((tcp_hdr_len / 4) as u8) << 4;
        pkt[53] = 0x80 | 0x10 | 0x08 | 0x01; // CWR | ACK | PSH | FIN

        for (i, b) in pkt[hdr_len..].iter_mut().enumerate() {
            *b = (i as u8).wrapping_mul(31).wrapping_add(7);
        }

        let mut gso = GsoState::default();
        let mut out = [0u8; 2048];
        let mut segs = Vec::new();

        if let Some(len) = process_vnet_read(&vnet, vnet.len(), &mut gso, &mut out) {
            segs.push(out[..len].to_vec());
        }
        while let Some(len) = emit_gso_segment(&vnet, &mut gso, &mut out) {
            segs.push(out[..len].to_vec());
        }

        assert_eq!(segs.len(), 4);
        assert_eq!(segs[0].len(), hdr_len + mss);
        assert_eq!(segs[1].len(), hdr_len + mss);
        assert_eq!(segs[2].len(), hdr_len + mss);
        assert_eq!(segs[3].len(), hdr_len + 500);

        let mut reassembled = Vec::new();
        for (idx, seg) in segs.iter().enumerate() {
            let expected_plen = (seg.len() - 40) as u16;
            assert_eq!(u16::from_be_bytes([seg[4], seg[5]]), expected_plen);
            let expected_seq = base_seq.wrapping_add((idx * mss) as u32);
            assert_eq!(
                u32::from_be_bytes([seg[44], seg[45], seg[46], seg[47]]),
                expected_seq
            );
            assert_eq!(
                verify_ipv6_tcp_checksum(seg),
                0,
                "segment {idx} checksum invalid"
            );
            let flags = seg[53];
            if idx == 0 {
                assert_ne!(flags & 0x80, 0, "CWR preserved on first segment");
            } else {
                assert_eq!(flags & 0x80, 0, "CWR cleared after first segment");
            }
            if idx < 3 {
                assert_eq!(flags & 0x09, 0, "FIN/PSH cleared on non-last segment");
            } else {
                assert_eq!(flags & 0x09, 0x09, "FIN/PSH preserved on last segment");
            }
            reassembled.extend_from_slice(&seg[hdr_len..]);
        }
        assert_eq!(reassembled, vnet[VNET_HDR_LEN + hdr_len..]);
    }
}
