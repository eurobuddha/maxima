package com.eurobuddha.maxima.app;

import android.content.Context;
import android.content.pm.PackageManager;

/**
 * 0.7.0 (owner, 23 Dec 2026): this Parlons is ltd.pickledigital.parlons, signed with the new family key. The old
 * com.eurobuddha.maxima.app (old key, lost) can sit beside it on the same phone.
 *
 * ONE SEED, ONE SIGNER: an identity carries a wallet that signs with one-time (WOTS) keys and counts their uses. If
 * the same identity runs in both apps, each counts on its own and both sign with the same leaves, which leaks the keys
 * and lets the funds be stolen. So no identity is brought in (backup restore or phrase restore) while the old app is
 * still installed: back up in the old app, uninstall it, then restore here.
 */
public final class OldParlons {
    private OldParlons() {}

    public static final String PACKAGE = "com.eurobuddha.maxima.app";

    /** True while the old Parlons is installed (needs the package in the manifest's queries). */
    public static boolean installed(Context zCtx) {
        try {
            zCtx.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException absent) {
            return false;
        } catch (RuntimeException e) {
            return true;   // can't tell: refuse rather than risk two signers
        }
    }
}
