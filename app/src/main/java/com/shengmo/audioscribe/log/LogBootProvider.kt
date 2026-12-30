package com.shengmo.audioscribe.log

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri

/**
 * 空实现的 ContentProvider，仅利用“ContentProvider.onCreate 早于 Application.onCreate”这一时序，
 * 在进程最早阶段初始化日志并安装全局未捕获异常处理器——这样连 Application 初始化阶段的崩溃
 * 也能落盘（并在下次启动时出现在日志页）。
 *
 * 只在清单里注册、exported=false，不对外提供任何数据。
 */
class LogBootProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        context?.let { ctx ->
            runCatching { SmLogAndroid.init(ctx) }
        }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
