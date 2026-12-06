package com.dkapp.ui

import androidx.annotation.DrawableRes

/**
 * 丹麦主题动态桌面图标预览条目（:app 传入矢量 bg/fg 资源 ID，Settings 零位图叠加预览）。
 */
data class AppIconPreview(
    val key: String,
    val zhName: String,
    val enName: String,
    @param:DrawableRes val bgResId: Int,
    @param:DrawableRes val fgResId: Int
)
