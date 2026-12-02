package com.lingji.agent.image

/**
 * 对话级图片存储：按积累顺序编号（1,2,3…）。
 * 安卓 ConversationImageStore 继承 [InMemoryImageStore]；桌面直接使用同一实现。
 */
interface ImageStore {
    fun addImages(uris: List<String>): List<Int>
    fun getImage(number: Int): String?
    fun getImageCount(): Int
    fun clear()
}

open class InMemoryImageStore : ImageStore {
    private val images = mutableMapOf<Int, String>()
    private var nextNumber = 1

    @Synchronized
    override fun addImages(uris: List<String>): List<Int> {
        if (uris.isEmpty()) return emptyList()
        val numbers = mutableListOf<Int>()
        for (uri in uris) {
            images[nextNumber] = uri
            numbers.add(nextNumber)
            nextNumber++
        }
        return numbers
    }

    @Synchronized
    override fun getImage(number: Int): String? = images[number]

    @Synchronized
    override fun getImageCount(): Int = images.size

    @Synchronized
    override fun clear() {
        images.clear()
        nextNumber = 1
    }
}
