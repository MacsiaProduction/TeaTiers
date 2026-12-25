package com.macsia.teatiers.ui.board

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.util.Locale

// The default strings are Russian (#94). Android otherwise applies the device's plural
// rules to those fallback strings, so an English device renders "8 чая".
internal fun boardResources(context: Context): Resources =
    context.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag("ru")) }).resources

@Composable
internal fun boardQuantity(@PluralsRes id: Int, count: Int, vararg args: Any): String {
    val context = LocalContext.current
    val resources = remember(context, LocalConfiguration.current) { boardResources(context) }
    return resources.getQuantityString(id, count, *args)
}
