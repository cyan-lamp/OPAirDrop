/* SPDX-License-Identifier: GPL-2.0-only */
/* Included by the PAS native-monitor companion, after its counter ops. */
#include <linux/jiffies.h>
#include <linux/spinlock.h>

static bool passthru_awdl_rx_dedup;
module_param(passthru_awdl_rx_dedup, bool, 0644);
MODULE_PARM_DESC(passthru_awdl_rx_dedup,
	"PAS-only: suppress identical unicast AWDL Retry frames for 500ms");
static atomic64_t opairshare_awdl_rx_duplicates = ATOMIC64_INIT(0);
module_param_cb(opairshare_awdl_rx_duplicates, &opairshare_aux_count_ops,
		&opairshare_awdl_rx_duplicates, 0444);

/* Compact L1-friendly duplicate cache: IEEE 802.11 tuple (TA, SeqCtrl, TID)
 * plus AWDL sequence, IPv6 total length, and first 16 bytes of L4 header
 * (TCP src/dst port + 32-bit seq + 32-bit ack + flags). Only Retry frames
 * scan the 64-entry ring (~2.5 KB total); non-Retry frames do an O(1) insert
 * without copying 1500B payloads under IRQ-off spinlock.
 */
#define OPAIRSHARE_AWDL_RX_CACHE 64
#define OPAIRSHARE_AWDL_RX_MAX 2300
#define OPAIRSHARE_AWDL_RX_L4_BYTES 16
struct opairshare_awdl_rx_entry {
	unsigned long stamp;
	u16 len;
	u16 seq_ctrl;
	u16 awdl_seq;
	u8 tid;
	u8 l4_len;
	u8 ta[6];
	u8 l4[OPAIRSHARE_AWDL_RX_L4_BYTES];
};
static struct opairshare_awdl_rx_entry opairshare_awdl_rx_cache[OPAIRSHARE_AWDL_RX_CACHE];
static DEFINE_SPINLOCK(opairshare_awdl_rx_lock);
static unsigned int opairshare_awdl_rx_next;

static void opairshare_awdl_rx_reset(void)
{
	unsigned long flags;
	unsigned int i;
	spin_lock_irqsave(&opairshare_awdl_rx_lock, flags);
	for (i = 0; i < OPAIRSHARE_AWDL_RX_CACHE; i++)
		opairshare_awdl_rx_cache[i].len = 0;
	opairshare_awdl_rx_next = 0;
	spin_unlock_irqrestore(&opairshare_awdl_rx_lock, flags);
}

static bool opairshare_awdl_rx_duplicate(struct sk_buff *skb,
				  struct net_device *target, u16 rtlen)
{
	static const u8 llc[8] = {0xaa, 0xaa, 3, 0, 0x17, 0xf2, 8, 0};
	u8 header[48];
	u8 l4[OPAIRSHARE_AWDL_RX_L4_BYTES];
	u16 fc, seq_ctrl, awdl_seq;
	u8 tid, l4_len = 0;
	unsigned int bytes, ip_payload, i;
	unsigned long flags, now = jiffies;
	bool duplicate = false;

	if (!READ_ONCE(passthru_awdl_rx_dedup) ||
	    skb_copy_bits(skb, rtlen, header, sizeof(header)))
		return false;
	fc = header[0] | (header[1] << 8);
	/* Do not touch management, multicast, fragments, other TIDs/protocols,
	 * or packets addressed to another interface. Unsupported input passes.
	 */
	if ((fc & ~0x0800) != 0x0088 || (header[22] & 0x0f) ||
	    (header[4] & 1) || memcmp(header + 4, target->dev_addr, 6) ||
	    memcmp(header + 26, llc, sizeof(llc)) ||
	    header[34] != 3 || header[35] != 4 ||
	    header[40] != 0x86 || header[41] != 0xdd ||
	    (header[42] >> 4) != 6)
		return false;
	ip_payload = (header[46] << 8) | header[47];
	bytes = 42 + 40 + ip_payload - 4;
	if (bytes > OPAIRSHARE_AWDL_RX_MAX || rtlen + 4 + bytes > skb->len)
		return false;

	seq_ctrl = header[22] | ((u16)header[23] << 8);
	tid = header[24] & 0x0f;
	awdl_seq = header[36] | ((u16)header[37] << 8);
	if (ip_payload > 0 && rtlen + 82 < skb->len) {
		l4_len = min_t(unsigned int, ip_payload, OPAIRSHARE_AWDL_RX_L4_BYTES);
		if (rtlen + 82 + l4_len > skb->len ||
		    skb_copy_bits(skb, rtlen + 82, l4, l4_len))
			l4_len = 0;
	}

	spin_lock_irqsave(&opairshare_awdl_rx_lock, flags);
	if (fc & 0x0800) {
		for (i = 0; i < OPAIRSHARE_AWDL_RX_CACHE; i++) {
			struct opairshare_awdl_rx_entry *c = &opairshare_awdl_rx_cache[i];
			if (c->len != bytes || c->seq_ctrl != seq_ctrl ||
			    c->awdl_seq != awdl_seq || c->tid != tid ||
			    c->l4_len != l4_len ||
			    time_after(now, c->stamp + msecs_to_jiffies(500)) ||
			    memcmp(c->ta, header + 10, 6) ||
			    (l4_len && memcmp(c->l4, l4, l4_len)))
				continue;
			duplicate = true;
			/* Keep the first-arrival deadline: retries cannot extend it. */
			atomic64_inc(&opairshare_awdl_rx_duplicates);
			break;
		}
	}
	if (!duplicate) {
		struct opairshare_awdl_rx_entry *e =
			&opairshare_awdl_rx_cache[opairshare_awdl_rx_next++ & (OPAIRSHARE_AWDL_RX_CACHE - 1)];
		e->stamp = now;
		e->len = (u16)bytes;
		e->seq_ctrl = seq_ctrl;
		e->awdl_seq = awdl_seq;
		e->tid = tid;
		e->l4_len = l4_len;
		memcpy(e->ta, header + 10, 6);
		if (l4_len)
			memcpy(e->l4, l4, l4_len);
	}
	spin_unlock_irqrestore(&opairshare_awdl_rx_lock, flags);
	return duplicate;
}
