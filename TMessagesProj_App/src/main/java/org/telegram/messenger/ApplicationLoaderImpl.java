package org.telegram.messenger;

import android.app.Activity;
import android.content.Context;
import android.view.ViewGroup;

import org.telegram.messenger.regular.BuildConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.UpdateAppAlertDialog;
import org.telegram.ui.Components.UpdateLayout;
import org.telegram.ui.IUpdateLayout;

public class ApplicationLoaderImpl extends ApplicationLoader {
    @Override
    protected String onGetApplicationId() {
        return BuildConfig.APPLICATION_ID;
    }

    // Flash: Release updates come from Naruto's server, so the
    // original update sheet and drawer banner (upstream wires them
    // only in the standalone module) must exist here too; without
    // them a non-forced update never showed any sheet in Release.
    // Flash X Release is distributed outside Google Play: it is a
    // standalone build for update purposes. Without this,
    // LaunchActivity.checkAppUpdate returned immediately and the
    // Admin-published update never appeared in Release.
    @Override
    protected boolean isStandalone() {
        return true;
    }

    @Override
    public boolean showUpdateAppPopup(Context context,
                                      TLRPC.TL_help_appUpdate update,
                                      int account) {
        try {
            (new UpdateAppAlertDialog(context, update, account)).show();
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
        return true;
    }

    @Override
    public IUpdateLayout takeUpdateLayout(Activity activity,
                                          ViewGroup sideMenuContainer) {
        return new UpdateLayout(activity, sideMenuContainer);
    }
}
