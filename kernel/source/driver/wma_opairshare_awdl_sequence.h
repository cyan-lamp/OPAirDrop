/* SPDX-License-Identifier: GPL-2.0-only */
/* Helpers called only under opairshare_bridge_lock for the sole PAS instance.
 * Opt-in host ownership was verified at original wonder0 injection: native
 * radiotap RATE-only, Sequence Control zero, no TX_FLAGS/NOSEQ directive.
 * Wonder can rebuild radiotap; its later absence alone is not that proof.
 *
 * Tracked per-peer (up to 16 peers) x 16 TIDs so concurrent peers do not
 * interleave sequence numbers and induce artificial receiver gaps.
 */
#define OPAIRSHARE_SEQ_PEERS 16
struct opairshare_seq_peer {
	bool used;
	u8 mac[6];
	u16 seq[16];
};
static struct opairshare_seq_peer opairshare_awdl_seq_peers[OPAIRSHARE_SEQ_PEERS];
static unsigned int opairshare_awdl_seq_next_evict;

static void opairshare_awdl_sequence_reset(void)
{
	memset(opairshare_awdl_seq_peers, 0, sizeof(opairshare_awdl_seq_peers));
	opairshare_awdl_seq_next_evict = 0;
}

static bool opairshare_awdl_sequence_scope(const u8 *rt, u16 fc, const u8 *hdr)
{
	u32 present = rt[4] | (rt[5] << 8) | (rt[6] << 16) | ((u32)rt[7] << 24);
	/* Current ABI uses a 9-byte RATE-only header; Wonder may replace it
	 * by a 9-byte empty header. Other layouts and any explicit directives
	 * are outside this experiment. Keep nonzero or fragmented input intact.
	 */
	return !rt[0] && rt[2] == 9 && !rt[3] &&
		(present == 0 || present == 4) && fc == 0x0088 &&
		!hdr[22] && !hdr[23];
}

static u16 opairshare_awdl_sequence_allocate(const u8 *ra, u8 tid)
{
	unsigned int i, slot = OPAIRSHARE_SEQ_PEERS;
	u16 seq;

	for (i = 0; i < OPAIRSHARE_SEQ_PEERS; i++) {
		if (opairshare_awdl_seq_peers[i].used &&
		    !memcmp(opairshare_awdl_seq_peers[i].mac, ra, 6)) {
			slot = i;
			break;
		}
		if (!opairshare_awdl_seq_peers[i].used && slot == OPAIRSHARE_SEQ_PEERS)
			slot = i;
	}
	if (slot == OPAIRSHARE_SEQ_PEERS) {
		slot = opairshare_awdl_seq_next_evict++ & (OPAIRSHARE_SEQ_PEERS - 1);
		memset(&opairshare_awdl_seq_peers[slot], 0,
		       sizeof(opairshare_awdl_seq_peers[slot]));
	}
	if (!opairshare_awdl_seq_peers[slot].used) {
		opairshare_awdl_seq_peers[slot].used = true;
		memcpy(opairshare_awdl_seq_peers[slot].mac, ra, 6);
	}
	seq = opairshare_awdl_seq_peers[slot].seq[tid & 15];
	opairshare_awdl_seq_peers[slot].seq[tid & 15] = (seq + 1) & 0x0fff;
	return seq << 4;
}

static void opairshare_awdl_sequence_apply(u8 *frame, u16 seq_control)
{
	frame[22] = seq_control & 0xff;
	frame[23] = seq_control >> 8;
}
