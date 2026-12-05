package me.rerere.rikkahub.utils

import android.content.Context
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

object EmojiUtils {
    fun loadEmoji(context: Context): EmojiData {
        return context.assets.open("emoji/categories.with.modifiers.min.json")
            .bufferedReader()
            .use { inputStream ->
                val text = inputStream.readText()
                val json = JsonInstant.parseToJsonElement(text).jsonObject

                val version = json["@version"]?.jsonPrimitive?.content ?: "unknown"
                val categories = json["emojis"]!!.jsonObject.map { (categoryName, categoryObject) ->
                    val subCategories =
                        categoryObject.jsonObject.map { (subCategoryName, subCategoryObject) ->
                            val emojis =
                                subCategoryObject.jsonArray.map { emojiObject ->
                                    val name = emojiObject.jsonObject["name"]?.jsonPrimitive?.content ?: "unknown"
                                    val emoji = emojiObject.jsonObject["emoji"]?.jsonPrimitive?.content ?: "unknown"
                                    val code =
                                        emojiObject.jsonObject["code"]?.jsonArray?.map { it.jsonPrimitive.content }
                                            ?: emptyList()

                                    Emoji(
                                        name = name,
                                        emoji = emoji,
                                        code = code
                                    )
                                }

                            EmojiSubCategory(
                                name = subCategoryName,
                                emojis = emojis
                            )
                        }

                    EmojiCategory(
                        name = categoryName,
                        subCategories = subCategories
                    )
                }

                EmojiData(version, categories)
            }
    }

    /**
     * 将Unicode code points转换为emoji字符
     */
    fun codeToEmoji(codes: List<String>): String {
        return codes.joinToString("") { code ->
            val codePoint = code.toInt(16)
            String(Character.toChars(codePoint))
        }
    }

    /**
     * Hoisted: the old pair-compare allocated this set on every call
     * (~900K times for the People & Body tab alone).
     */
    private val SKIN_TONE_MODIFIERS = setOf("1F3FB", "1F3FC", "1F3FD", "1F3FE", "1F3FF")

    private val SKIN_TONE_ORDER = listOf("1F3FB", "1F3FC", "1F3FD", "1F3FE", "1F3FF")

    /**
     * 检查两个emoji是否是同一个基础emoji的不同变体
     * 通过比较它们的基础code点（忽略肤色修饰符）来判断
     */
    fun areEmojiVariants(emoji1: Emoji, emoji2: Emoji): Boolean {
        val baseCodes1 = emoji1.code.filter { it !in SKIN_TONE_MODIFIERS }
        val baseCodes2 = emoji2.code.filter { it !in SKIN_TONE_MODIFIERS }

        return baseCodes1 == baseCodes2 && baseCodes1.isNotEmpty()
    }

    /**
     * 将emoji列表按变体分组
     * 返回Map，key是基础emoji（通常是第一个变体），value是所有变体的列表
     *
     * Single pass: the base key is computed once per emoji and rows
     * bucket by it (the old pairwise scan was O(n^2) with allocations per comparison:
     * ~904K calls on the largest category). Output is identical to the old algorithm,
     * including first-occurrence group order, tone ordering and exact-duplicate skipping
     * (pinned by EmojiVariantGroupingEquivalenceTest).
     */
    fun groupEmojisByVariants(emojis: List<Emoji>): Map<Emoji, List<Emoji>> {
        val buckets = LinkedHashMap<List<String>, MutableList<Emoji>>()
        val seen = HashSet<Emoji>(emojis.size)
        for (emoji in emojis) {
            if (!seen.add(emoji)) continue
            val base = emoji.code.filter { it !in SKIN_TONE_MODIFIERS }
            // A bare skin-tone sequence never matched in the pairwise version (empty base
            // never grouped); keep those singleton so behavior is identical.
            val key = if (base.isEmpty()) listOf("__self__", emoji.code.joinToString(" ")) else base
            buckets.getOrPut(key) { mutableListOf() }.add(emoji)
        }
        val grouped = LinkedHashMap<Emoji, List<Emoji>>()
        for (variants in buckets.values) {
            val sorted = if (variants.size > 1) {
                variants.sortedBy { variant ->
                    val skinTone = variant.code.find { it in SKIN_TONE_MODIFIERS }
                    skinTone?.let { SKIN_TONE_ORDER.indexOf(it) } ?: -1
                }
            } else {
                variants
            }
            grouped[sorted.first()] = sorted
        }
        return grouped
    }
}

data class EmojiData(
    val version: String,
    val categories: List<EmojiCategory> = emptyList(),
) {
    /**
     * 获取所有emoji的变体分组
     */
    fun getAllEmojiVariants(): Map<Emoji, List<Emoji>> {
        val allEmojis = categories.flatMap { category ->
            category.subCategories.flatMap { subCategory ->
                subCategory.emojis
            }
        }
        return EmojiUtils.groupEmojisByVariants(allEmojis)
    }
}

data class EmojiCategory(
    val name: String,
    val subCategories: List<EmojiSubCategory>,
) {
    /**
     * Grouping result cached per category: re-tapping a tab used to
     * re-group the (now O(n)) list; the cache makes it free.
     */
    private val variantsCache: Map<Emoji, List<Emoji>> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        groupEmojisByVariants()
    }

    /**
     * 获取该分类下所有emoji的变体分组
     */
    fun getEmojiVariants(): Map<Emoji, List<Emoji>> = variantsCache

    private fun groupEmojisByVariants(): Map<Emoji, List<Emoji>> {
        val allEmojis = subCategories.flatMap { it.emojis }
        return EmojiUtils.groupEmojisByVariants(allEmojis)
    }
}

data class EmojiSubCategory(
    val name: String,
    val emojis: List<Emoji>,
)

data class Emoji(
    val name: String,
    val emoji: String,
    val code: List<String>, // Unicode code points (for example, ["1F600"] for grinning face)
)
