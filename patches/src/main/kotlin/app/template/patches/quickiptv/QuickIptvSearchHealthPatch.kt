package app.template.patches.quickiptv

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import app.template.patches.shared.Constants.COMPATIBILITY_QUICK_IPTV

private const val EXTENSION_CLASS = "Lapp/template/extension/QuickIptvSearchChecker;"

@Suppress("unused")
val quickIptvSearchHealthPatch = patch(
    name = "Quick IPTV Search-Only Health Check",
    description = "Includes: " +
        "(1) Disables automatic full-playlist background scanning on startup; " +
        "(2) Clears stale cached health results on startup and before fresh Search/Favorites passes; " +
        "(3) Automatically checks matching channels when searching or opening Favorites; " +
        "(4) Uses sequential, rate-safe checks with retry and generation tracking so playable streams aren't falsely marked failed and rows don't get stuck on \"Not checked yet\"; " +
        "(5) Bypasses the Play Store startup prompt.",
    default = true
) {
    compatibleWith(COMPATIBILITY_QUICK_IPTV)

    extendWith("extensions/extension.mpe")

    execute {
        // 1. Disable full-playlist background scanner in Lx30;->f(...)V
        HealthManagerBackgroundScanFingerprint.method.addInstructions(
            0,
            """
                invoke-static {}, $EXTENSION_CLASS->logBackgroundScanBlocked()V
                return-void
            """
        )

        // 2. Wipe persisted health store on startup in Lrj1;->d()Ljava/util/HashMap;
        PersistentHealthStoreLoadFingerprint.method.addInstructions(
            0,
            """
                invoke-static {p0}, $EXTENSION_CLASS->clearPersistentStore(Ljava/lang/Object;)Ljava/util/HashMap;
                move-result-object v0
                return-object v0
            """
        )

        // 3. Hook filtered search / favorites output in Ld63;->invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;
        //    Right after Ly30;-><init>(...)V and `move-object v3, v12`, before `return-object v3`.
        val resultInitIndex = SearchFilterCombineFingerprint.instructionMatches.last().index
        val insertIndex = resultInitIndex + 2
        SearchFilterCombineFingerprint.method.addInstructions(
            insertIndex,
            """
                move-object/from16 v0, p0
                invoke-static {v0, v4, v5, v9}, $EXTENSION_CLASS->onSearchOrFavoritesFiltered(Ljava/lang/Object;Ljava/lang/String;ZLjava/util/List;)V
            """
        )

        // 4. Bypass PairIP Play Store / sideload check in LicenseClient.checkLicense(Context)
        PairipLicenseCheckFingerprint.method.addInstructions(
            0,
            """
                invoke-static {}, $EXTENSION_CLASS->logPlayStoreBypass()V
                return-void
            """
        )
    }
}
