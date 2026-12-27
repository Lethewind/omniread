package dev.lethewind.omniread.comic

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.LruCache
import dev.lethewind.omniread.Engine
import dev.lethewind.omniread.Inference
import dev.lethewind.omniread.Region
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class SampleLine(
    val page: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val ja: String,
    val zh: String,
)

internal fun sampleScript(sample: Boolean, read: () -> String): Map<Bubble, Speech> {
    if (!sample) return emptyMap()
    val lines = try {
        Json { ignoreUnknownKeys = true }.decodeFromString<List<SampleLine>>(read())
    } catch (_: IOException) {
        return emptyMap()
    } catch (_: IllegalArgumentException) {
        return emptyMap()
    }
    return buildMap {
        for (line in lines) {
            if (line.page < 0 || line.zh.isBlank()) continue
            val region = runCatching { Region(line.left, line.top, line.right, line.bottom) }.getOrNull()
                ?: continue
            put(Bubble(line.page, region), Speech(line.ja, line.zh))
        }
    }
}

internal object JapaneseDictionary {
    private val words = mapOf(
        "ありがとう" to "谢谢", "ありがとうございます" to "非常感谢", "どうも" to "多谢",
        "おはよう" to "早上好", "おはようございます" to "早上好", "こんにちは" to "你好",
        "こんばんは" to "晚上好", "おやすみ" to "晚安", "さようなら" to "再见", "またね" to "回头见",
        "ただいま" to "我回来了", "おかえり" to "欢迎回来", "行ってきます" to "我出门了",
        "いただきます" to "我开动了", "ごめん" to "抱歉", "ごめんなさい" to "对不起",
        "すみません" to "不好意思", "大丈夫" to "没事", "大丈夫ですか" to "你没事吧",
        "わかった" to "明白了", "わからない" to "不知道", "はい" to "是", "いいえ" to "不是",
        "うん" to "嗯", "えっ" to "咦", "なに" to "什么", "何" to "什么", "どうして" to "为什么",
        "なんで" to "为什么", "本当" to "真的", "ほんと" to "真的", "うそ" to "骗人",
        "待って" to "等等", "ちょっと待って" to "等一下", "行こう" to "走吧", "いこう" to "走吧",
        "頑張って" to "加油", "がんばれ" to "加油", "すごい" to "好厉害", "やった" to "太好了",
        "かわいい" to "好可爱", "好き" to "喜欢", "大好き" to "最喜欢了", "助けて" to "救命",
        "危ない" to "危险", "やめて" to "住手", "早く" to "快点", "お願い" to "拜托了",
        "友達" to "朋友", "世界" to "世界", "日本語" to "日语", "冒険" to "冒险",
    )
    private val punctuation = Regex("[\\s　、。,.!?！？…「」『』〜～ー]+")
    fun lookup(text: String): Speech? {
        val key = text.replace(punctuation, "")
        val translation = words[key] ?: return null
        val end = when (text.trimEnd().lastOrNull()) {
            '?', '？' -> "？"
            '!', '！' -> "！"
            else -> ""
        }
        return Speech(text, translation + end)
    }

    // Small closed vocabulary for clean, single-line lettering. Reject low-confidence shapes
    // instead of substituting an unrelated line when the font or phrase is unfamiliar.
    private data class Shape(val aspect: Float, val ink: FloatArray) {
        fun distance(other: Shape): Float {
            if (aspect / other.aspect !in .78f..1.28f) return 1f
            var difference = 0f
            var weight = 0f
            for (i in ink.indices) {
                difference += abs(ink[i] - other.ink[i])
                weight += ink[i] + other.ink[i]
            }
            return difference / weight
        }
    }

    private fun shape(image: Bitmap, margin: Float): Shape? {
        val w = image.width
        val h = image.height
        val data = IntArray(w * h)
        image.getPixels(data, 0, w, 0, 0, w, h)
        var x0 = w
        var x1 = -1
        var y0 = h
        var y1 = -1
        val dx = (w * margin).toInt()
        val dy = (h * margin).toInt()
        for (y in dy until h - dy) for (x in dx until w - dx) {
            if (luminance(data[y * w + x]) >= 150) continue
            x0 = min(x, x0)
            x1 = max(x, x1)
            y0 = min(y, y0)
            y1 = max(y, y1)
        }
        val width = x1 - x0 + 1
        val height = y1 - y0 + 1
        if (width < 5 || height < 5) return null
        val cells = FloatArray(24 * 24)
        val unit = cells.size.toFloat() / (width * height)
        for (y in y0..y1) for (x in x0..x1) {
            if (luminance(data[y * w + x]) < 150) {
                val col = (x - x0) * 24 / width
                val row = (y - y0) * 24 / height
                cells[row * 24 + col] += unit
            }
        }
        return Shape(width.toFloat() / height, cells)
    }

    private val templates by lazy {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 48f }
        buildList {
            for (word in words.keys) {
                for (vertical in listOf(false, true)) {
                    val w = if (vertical) 64 else 48 * word.length + 16
                    val h = if (vertical) 48 * word.length + 16 else 64
                    val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(image)
                    canvas.drawColor(Color.WHITE)
                    if (vertical) {
                        word.forEachIndexed { i, char -> canvas.drawText(char.toString(), 8f, 48f + i * 48, paint) }
                    } else {
                        canvas.drawText(word, 8f, 48f, paint)
                    }
                    shape(image, 0f)?.let { add(word to it) }
                    image.recycle()
                }
            }
        }
    }

    fun recognize(image: Bitmap): Speech? {
        val scale = min(1f, 512f / max(image.width, image.height))
        val small = Bitmap.createScaledBitmap(
            image, max(1, (image.width * scale).roundToInt()), max(1, (image.height * scale).roundToInt()), true,
        )
        val target = shape(small, .1f)
        if (small !== image) small.recycle()
        if (target == null) return null
        val best = templates.minByOrNull { target.distance(it.second) } ?: return null
        return if (target.distance(best.second) < .29f) lookup(best.first) else null
    }
}

internal class ComicTranslator(private val disk: BubbleCache? = null) {
    private data class Request(val bubble: Bubble, val engine: Engine, val revision: Long = 0)
    private val cache = LruCache<Request, Speech>(160)

    suspend fun translate(
        ai: Inference,
        bubble: Bubble,
        sample: Speech?,
        preferSample: Boolean,
        image: suspend () -> Bitmap,
    ): Speech? {
        if (sample != null && preferSample) return sample
        val local = Request(bubble, Engine.OFFLINE)
        val request = if (ai.engine == Engine.OFFLINE) local else Request(bubble, ai.engine, ai.revision)
        cache.get(request)?.let { return it }
        val crop = image()
        if (request.engine != Engine.OFFLINE) {
            val key = ai.visionScope?.let { scope -> disk?.key(crop, scope) }
            if (key != null) {
                disk?.get(key)?.let { cached ->
                    return Speech(sample?.ja.orEmpty(), cached).also { cache.put(request, it) }
                }
            }
            val prompt = "识别这一个漫画气泡中的文字，按语境翻译成自然简短的简体中文。只输出中文译文，保留语气和标点。"
            val answer = try {
                ai.ask(prompt, crop)?.trim()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            currentCoroutineContext().ensureActive()
            if (!answer.isNullOrBlank()) {
                val result = Speech(sample?.ja.orEmpty(), answer.take(1000))
                if (key != null) disk?.put(key, result.zh)
                cache.put(request, result)
                return result
            }
        }
        cache.get(local)?.let { return it }
        val result = sample ?: JapaneseDictionary.recognize(crop) ?: return null
        cache.put(local, result)
        return result
    }
}
