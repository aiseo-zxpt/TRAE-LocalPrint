package com.localprint.core

/** 单份作业中的一页；只描述内容项与原始页号，不包含打印份数或界面选中状态。 */
data class JobPageRef<T>(val item: T, val pageIndex: Int)

/** 所有入口共用的“文件顺序 → 文件内选中页顺序”展开规则。 */
object JobPages {
    fun <T> of(items: List<T>, selectedPages: (T) -> List<Int>): List<JobPageRef<T>> {
        val result = ArrayList<JobPageRef<T>>()
        for (item in items) {
            for (pageIndex in selectedPages(item)) result += JobPageRef(item, pageIndex)
        }
        return result
    }
}
