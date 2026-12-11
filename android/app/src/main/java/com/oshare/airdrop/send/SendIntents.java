package com.oshare.airdrop.send;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import java.util.ArrayList;

/** 发送面板的 Intent 判定与系统文档选择器组装。 */
public final class SendIntents {
    private SendIntents() {}

    /** 是否为系统分享入口（单文件或多文件）。 */
    public static boolean isShare(Intent intent) {
        if (intent == null) {
            return false;
        }
        String action = intent.getAction();
        return Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action);
    }

    /** 构造系统多文件选择器 Intent。 */
    public static Intent pickerIntent() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType("*/*");
        picker.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        return picker;
    }

    /** 选择器的结果拼成一条我们认识的 {@code SEND_MULTIPLE}；一个文件都没有时返回 {@code null}。 */
    public static Intent shareOf(int result, Intent data) {
        if (result != Activity.RESULT_OK || data == null) {
            return null;
        }
        ArrayList<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int index = 0; index < clip.getItemCount(); index++) {
                Uri uri = clip.getItemAt(index).getUri();
                if (uri != null) {
                    uris.add(uri);
                }
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) {
            return null;
        }
        Intent share = new Intent(Intent.ACTION_SEND_MULTIPLE);
        share.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        return share;
    }
}
