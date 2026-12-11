/* SPDX-License-Identifier: GPL-2.0-only */
/*
 * QDF aliases over the single-source wondertap.h ABI header
 * (canonical source: kernel/source/wonder/include/wonder/wondertap.h,
 * materialized alongside this header as wondertap_base.h by apply-source.sh).
 */
#ifndef __QDF_WONDERTAP_H__
#define __QDF_WONDERTAP_H__

#include "wondertap_base.h"

/* ---- QDF aliases used by the qcacld / DP overlay ---- */
/* Four-byte wire descriptor wonder places immediately before skb->data;
 * mirrors struct wonder_txd (bool is one byte in the kernel). */
typedef struct qdf_wonder_txd {
	uint8_t is_unicast;
	uint8_t frame_type;
	uint8_t tid;
	uint8_t reserved;
} qdf_wonder_txd_t;

#define QDF_WONDERTAP_FILTER_TYPE_FRAME WONDERTAP_FILTER_TYPE_FRAME

typedef enum wondertap_rate_preamble qdf_wondertap_rate_preamble_t;
typedef enum wondertap_rate_bw qdf_wondertap_rate_bw_t;
typedef enum wondertap_rate_gi qdf_wondertap_rate_gi_t;
typedef enum wondertap_filter_type qdf_wondertap_filter_type_t;
typedef struct wondertap_set_freq_params qdf_wondertap_set_freq_params_t;
typedef struct wondertap_fixed_tx_rate_params qdf_wondertap_tx_rate_params_t;
typedef struct wondertap_tx_rate_mask_params qdf_wondertap_tx_rate_mask_params_t;
typedef struct wondertap_deinit_params qdf_wondertap_deinit_params_t;
typedef struct wondertap_init_params qdf_wondertap_init_params_t;
typedef struct wondertap_frame_filter_params qdf_wondertap_frame_filter_params_t;
typedef struct wondertap_capability qdf_wondertap_capability_t;
typedef struct wondertap_ops qdf_wondertap_ops_t;
typedef struct wondertap_priv qdf_wondertap_priv_t;

#endif /* __QDF_WONDERTAP_H__ */
