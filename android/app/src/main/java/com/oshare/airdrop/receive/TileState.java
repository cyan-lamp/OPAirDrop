package com.oshare.airdrop.receive;

import com.oshare.airdrop.AirdropTile;
import com.oshare.airdrop.L10n;

/**
 * 磁贴的三态判定（评审 P1-24：从 {@code AirdropTile} 里切出来的纯函数层）。
 *
 * <p>零 Android 依赖（Tile 的状态常量用文档值写成字面量），真值表钉在
 * {@code AirdropTileTest} 里：想收而服务没起来、在听而链路不在，都是**可点的灰**
 * ——STATE_UNAVAILABLE 会让 {@code Tile.click()} 直接 return，把「点一下重试」写在
 * 一格点不动的灰块上是旧版的真 bug。
 */
public final class TileState {

    private TileState() {
    }

    /** 文档值：{@code Tile.STATE_INACTIVE = 1}、{@code Tile.STATE_ACTIVE = 2}。 */
    public static final int INACTIVE = 1;
    public static final int ACTIVE = 2;

    /**
     * 三态判定：想收而服务没起来、在听而链路不在，都回可点的灰；只有「在听且链路在」
     * 才亮绿灯。
     */
    public static int stateOf(boolean wanted, boolean live, boolean linked) {
        if (wanted && !live) {
            return INACTIVE;
        }
        if (live && !linked) {
            return INACTIVE;
        }
        return live ? ACTIVE : INACTIVE;
    }

    /** 与 {@link #stateOf} 配对的副标题；绿灯返回 {@code null}（系统用默认文案）。 */
    public static String subtitleOf(boolean wanted, boolean live, boolean linked, boolean settling,
            String trouble) {
        if (wanted && !live) {
            // 刚点过「开」的两秒里，服务还可能在那次异步绑定的路上，这一段不该被说成失败。
            return settling
                    ? L10n.tr("正在启动…", "正在啟動…", "Starting…", "起動中…", "시작 중…")
                    : L10n.tr("监听没起来，点一下重试", "監聽未啟動，點擊重試", "Listener stopped; tap to retry", "待機開始に失敗、タップして再試行", "수신 시작 실패, 탭하여 재시도");
        }
        if (live && !linked) {
            return trouble == null || trouble.isEmpty()
                    ? L10n.tr("链路未建立，点这里建链", "鏈路未建立，點擊此處建鏈", "Link not ready; tap to set up", "リンク未構築、タップして設定", "링크 미연결, 탭하여 설정")
                    : trouble;
        }
        return null;
    }
}
