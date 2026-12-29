package org.noxfold.fixture.saf;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import java.io.File;

/** Each operation needs a fresh, private marker prepared by the test operator. */
public final class Signal extends BroadcastReceiver {
    static final int RW = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;

    @Override public void onReceive(Context context, Intent intent) {
        if (context.getPackageManager().checkSignatures(TestDocuments.APP, TestDocuments.TARGET)
                != PackageManager.SIGNATURE_MATCH) return;
        String op = intent.getAction();
        if (!"grant".equals(op) && !"revoke".equals(op) && !"notify".equals(op)) return;
        File marker = new File(context.getFilesDir(), "allow-" + op);
        if (!marker.isFile() || !marker.delete()) return;
        if ("grant".equals(op)) {
            context.grantUriPermission(TestDocuments.TARGET, TestDocuments.TREE,
                    RW | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        } else if ("revoke".equals(op)) {
            context.revokeUriPermission(TestDocuments.TARGET, TestDocuments.TREE, RW);
        } else {
            context.getContentResolver().notifyChange(TestDocuments.TREE, null, 0);
        }
        if (isOrderedBroadcast()) setResultCode(Activity.RESULT_OK);
    }
}
