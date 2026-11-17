package com.example.mapapp

import android.content.Context

/**
 * Build stamp embedded by the `generateBuildInfo` Gradle task.
 *
 * The strings come from `build/generated/buildinfo/res/values/build_info.xml`, which is
 * written at *execution* time on every build, so the values are the real compile time,
 * git revision and dirty state rather than anything frozen at configuration time.
 */
object BuildInfo {
    /** One-liner for tight spots, e.g. "Build 2026-04-12 18:03 · ccad9a0". */
    fun short(context: Context) = context.getString(R.string.build_info_short)

    /** Multi-line detail for the About/Build dialog. */
    fun detail(context: Context) = context.getString(R.string.build_info_full)
}
