package com.vellivex.messenger;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.widget.Button;

/** Test APK only. Used on disposable ATD images that omit DocumentsUI. */
public final class PickerFixtureGrantActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        final String caller = getCallingPackage();
        if (caller == null || !getPackageName().equals(caller + ".test")
                || !Intent.ACTION_OPEN_DOCUMENT_TREE.equals(getIntent().getAction())
                || getPackageManager().checkSignatures(caller, getPackageName()) != PackageManager.SIGNATURE_MATCH) {
            finish();
            return;
        }
        Button choose = new Button(this);
        choose.setText("Allow shared QA folder");
        choose.setOnClickListener(view -> {
            Intent grant = new Intent().setData(DocumentsContract.buildTreeDocumentUri(
                getPackageName() + ".attachmentfixtures", "share"))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            setResult(RESULT_OK, grant);
            finish();
        });
        setContentView(choose);
    }
}
