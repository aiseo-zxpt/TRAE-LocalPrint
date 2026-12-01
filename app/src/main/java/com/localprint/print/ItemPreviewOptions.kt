package com.localprint.print

import com.localprint.core.FitMode
import com.localprint.core.Orientation

/** 条目渲染参数快照；选项弹窗的未保存草稿与已保存条目通过同一类型进入拼版预览。 */
data class ItemPreviewOptions(
    val fit: FitMode,
    val rotate: Int,
    val sharpen: Int,
    val orientation: Orientation?,
    val pageScales: Map<Int, Float>
) {
    fun scaleFor(pageIndex: Int): Float = pageScales[pageIndex] ?: 1f

    companion object {
        fun from(item: PrintItem): ItemPreviewOptions = ItemPreviewOptions(
            fit = item.fit,
            rotate = item.rotate,
            sharpen = item.sharpen,
            orientation = item.orientation,
            pageScales = item.pageScales.toMap()
        )
    }
}
