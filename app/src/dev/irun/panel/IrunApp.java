// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irun.panel;

import android.app.Application;
import android.content.Context;

/**
 * The application: its base context is in the app's language (LocaleHelper), so the
 * services and the notifications (DownloadService) and the application context the
 * activities' long-lived work uses speak it too.
 */
public final class IrunApp extends Application {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(LocaleHelper.wrap(base));
    }
}
