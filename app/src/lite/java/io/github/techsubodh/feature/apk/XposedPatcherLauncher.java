package io.github.techsubodh.feature.apk;

import io.github.techsubodh.ui.common.util.DialogUtil;

import com.honey.product.R;
import android.content.Intent;
import android.net.Uri;

import java.io.File;

/** Lite-flavor host: the Xposed-patcher engines are not bundled. */
public final class XposedPatcherLauncher {

    private XposedPatcherLauncher() {
    }

    public static void open(io.github.techsubodh.ui.main.MainActivity context,
                            io.github.techsubodh.ui.common.util.DialogUtil dialogUtil,
                            boolean pane1, File file, String fileName) {
        context.handler.post(() -> new com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle(R.string.xposed_patcher_lite_title)
                .setMessage(R.string.xposed_patcher_lite_message)
                .setPositiveButton(R.string.download, (dialog, which) -> context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/tech-subodh/SB_Manager/releases"))))
                .setNegativeButton(android.R.string.cancel, null)
                .show());
    }
}
