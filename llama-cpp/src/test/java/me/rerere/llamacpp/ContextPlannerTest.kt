package me.rerere.llamacpp

import me.rerere.locallm.MemoryGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextPlannerTest {

    private fun tools(count: Int, bytesEach: Int = 700) =
        (1..count).map { ToolDeclaration("tool_$it", bytesEach) }

    private val plentyOfRam = 12_000_000_000L

    /** Free memory whose MemoryGuard budget (70%) is [bytes], give or take a few bytes. */
    private fun ramFor(bytes: Long): Long = (bytes / MemoryGuard.MEASURED_LOAD_FRACTION).toLong() + 10

    private fun plan(
        model: FakeModel,
        availableRamBytes: Long = plentyOfRam,
        tools: List<ToolDeclaration> = tools(40),
        maxContext: Int? = null,
        replyTokens: Int? = null,
    ): ContextPlan = ContextPlanner.plan(model::measure, availableRamBytes, tools, 500, maxContext, replyTokens)!!

    /** A dense model with a big cache: 36 layers of 8 KV heads of 128, 144 KiB a token at f16. */
    private fun bigCacheModel() = FakeModel(
        weightsBytes = 2_400_000_000L,
        f16CacheBytesPerToken = 36L * 8 * 128 * 2 * 2,
        computeBytes = 250_000_000L,
    )

    // the ladder ---------------------------------------------------------------------------

    @Test
    fun `picks the largest rung that fits memory, up to 16K`() {
        val plan = plan(FakeModel())
        assertEquals(16384, plan.nCtx)
        assertEquals(KvCacheType.F16, plan.cacheTypeK)
    }

    @Test
    fun `never exceeds the model's trained context`() {
        assertEquals(8192, plan(FakeModel(nCtxTrain = 8192)).nCtx)
    }

    @Test
    fun `a model trained for less than the smallest rung gets its own size`() {
        assertEquals(2048, plan(FakeModel(nCtxTrain = 2048)).nCtx)
    }

    @Test
    fun `steps down a rung when the bigger one does not fit`() {
        val model = FakeModel()
        val available = ramFor(model.residentAt(8192, KvCacheType.F16))
        val plan = plan(model, available)
        assertEquals(8192, plan.nCtx)
        assertEquals("a small cache stays f16", KvCacheType.F16, plan.cacheTypeK)
    }

    // the measurement ----------------------------------------------------------------------

    @Test
    fun `the plan is sized from two dry runs of the load and carries what they measured`() {
        val model = FakeModel()
        val plan = plan(model)
        assertEquals(
            "f16 measured at the two sizes only",
            listOf(4096 to KvCacheType.F16, 8192 to KvCacheType.F16),
            model.measured,
        )
        assertEquals("16K read off the line through them", model.residentAt(16384, KvCacheType.F16), plan.residentBytes)
    }

    @Test
    fun `a looped model is sized by its measured cache, not by the layers its file lists`() {
        // Nanbeige4.3-3B: 22 layers run twice. Its file declares 22 layers, the loaded model has 44,
        // each with its own cache. Sized from the 22, it was offered twice the context it can hold.
        val perLayer = 8L * 128 * 2 * 2
        val looped = FakeModel(weightsBytes = 2_800_000_000L, f16CacheBytesPerToken = 44 * perLayer, architecture = "nanbeige")
        val asTheFileCounts = FakeModel(weightsBytes = 2_800_000_000L, f16CacheBytesPerToken = 22 * perLayer, architecture = "nanbeige")
        // Room for the 22-layer cache at 16K, not for the 44-layer one, even quantised.
        val available = ramFor(asTheFileCounts.residentAt(16384, KvCacheType.F16))
        assertTrue(looped.residentAt(16384, KvCacheType.Q8_0) > asTheFileCounts.residentAt(16384, KvCacheType.F16))

        assertEquals(16384, plan(asTheFileCounts, available).nCtx)
        val plan = plan(looped, available)
        assertEquals(8192, plan.nCtx)
        assertEquals(KvCacheType.F16, plan.cacheTypeK)
    }

    @Test
    fun `a model that cannot be measured has no plan`() {
        assertNull(ContextPlanner.plan({ _, _ -> null }, plentyOfRam, emptyList(), 0))
        // The second size failing is as bad as the first.
        val model = FakeModel()
        assertNull(
            ContextPlanner.plan({ nCtx, cache -> if (nCtx == 4096) model.measure(nCtx, cache) else null }, plentyOfRam, emptyList(), 0),
        )
    }

    // the cache type -----------------------------------------------------------------------

    @Test
    fun `a dense model with a big cache quantises it before giving up context, K and V alike`() {
        val model = bigCacheModel()
        // 16K fits with a q8_0 cache, not with an f16 one.
        val available = ramFor(model.residentAt(16384, KvCacheType.Q8_0))
        assertTrue(model.residentAt(16384, KvCacheType.F16) > model.residentAt(16384, KvCacheType.Q8_0))

        val plan = plan(model, available)

        assertEquals(16384, plan.nCtx)
        assertEquals(KvCacheType.Q8_0, plan.cacheTypeK)
        assertEquals("a K and V of different types read prompts many times slower", plan.cacheTypeK, plan.cacheTypeV)
        assertEquals(model.residentAt(16384, KvCacheType.Q8_0), plan.residentBytes)
    }

    @Test
    fun `a big cache that fits in f16 stays f16 and q8_0 is never measured`() {
        val model = bigCacheModel()
        val plan = plan(model)
        assertEquals(16384, plan.nCtx)
        assertEquals(KvCacheType.F16, plan.cacheTypeK)
        assertTrue(model.measured.none { it.second == KvCacheType.Q8_0 })
    }

    @Test
    fun `a small cache or recurrent state is never quantised`() {
        val big = bigCacheModel()
        val models = listOf(
            "small cache" to FakeModel(),
            "recurrent" to FakeModel(f16CacheBytesPerToken = big.f16CacheBytesPerToken, recurrent = true),
        )
        models.forEach { (label, model) ->
            // The smaller rung fits in f16; 16K would fit only quantised.
            val available = ramFor(model.residentAt(8192, KvCacheType.F16))
            val plan = plan(model, available)
            assertEquals(label, 8192, plan.nCtx)
            assertEquals(label, KvCacheType.F16, plan.cacheTypeK)
            assertTrue(label, model.measured.none { it.second == KvCacheType.Q8_0 })
        }
    }

    @Test
    fun `a sliding window whose cache keeps growing is quantised like any big cache`() {
        // A window cache kept full-size grows with the whole context on every layer, as Spark's
        // did, so a model is judged by what its cache measures, not by having a window.
        val model = FakeModel(
            weightsBytes = 2_400_000_000L,
            f16CacheBytesPerToken = 36L * 4 * 256 * 2 * 2,
            computeBytes = 300_000_000L,
            slidingWindow = 512,
        )
        val available = ramFor(model.residentAt(16384, KvCacheType.Q8_0))

        val plan = plan(model, available)

        assertEquals(16384, plan.nCtx)
        assertEquals(KvCacheType.Q8_0, plan.cacheTypeK)
        assertEquals(plan.cacheTypeK, plan.cacheTypeV)
    }

    @Test
    fun `a window kept to its own size grows only with the full-attention layers and stays f16`() {
        // Spark-X2.6 with its window cache at 1,024 cells: 27 window layers stay at 108 MiB, and
        // only its 9 full-attention layers grow, 36 KiB a token.
        val windowCells = 27L * 1024 * 4096
        val model = object {
            val measured = mutableListOf<Int>()
            fun measure(nCtx: Int, cache: KvCacheType): MemoryMeasure {
                measured += nCtx
                val perToken = if (cache == KvCacheType.F16) 9L * 4096 else 9L * 4096 * 34 / 64
                return MemoryMeasure(nCtx, 2_400_000_000L, windowCells + perToken * nCtx, 300_000_000L, 1_048_576, 512, false, "spark2_5")
            }
        }
        val plan = ContextPlanner.plan(model::measure, plentyOfRam, tools(40), 500)!!
        assertEquals(16384, plan.nCtx)
        assertEquals("growth under the quantising line keeps f16", KvCacheType.F16, plan.cacheTypeK)
        assertEquals(
            "the line through 4K and 8K is exact at 16K, with three window states' room capped",
            2_400_000_000L + windowCells + 9L * 4096 * 16384 + 300_000_000L + PromptCheckpoints.MAX_BYTES,
            plan.residentBytes,
        )
        assertEquals(listOf(4096, 8192), model.measured)
    }

    // checkpoints --------------------------------------------------------------------------

    /** Spark-X2.6's window cache: 1,024 cells of 27 layers, 4 KiB each. */
    private val sparkWindowCache = 27L * 1024 * 4096

    /** LFM3's window cache (768 cells of 5 layers, 2 KiB each) and its 13 short-convolution states. */
    private val lfm3ConstantCache = 768L * 5 * 2048 + 13L * 6 * 2048 * 4

    @Test
    fun `a model whose cache is checkpointed is planned with room for three of its checkpoints`() {
        // What does not grow with the context bounds one checkpoint: the window cache holds the
        // window and a batch, and the recurrent state is the same at every size.
        val lfm3 = FakeModel(weightsBytes = 1_050_000_000L, f16CacheBytesPerToken = 6L * 2048, slidingWindow = 256, recurrent = true, constantCacheBytes = lfm3ConstantCache)
        val lfm3Plan = plan(lfm3)
        assertEquals(
            "three of LFM3's checkpoints, a few MB each",
            lfm3.measure(16384, KvCacheType.F16).residentBytes + 3 * lfm3ConstantCache,
            lfm3Plan.residentBytes,
        )
        assertTrue("far under the cap: ${3 * lfm3ConstantCache}", 3 * lfm3ConstantCache < 30L * 1024 * 1024)

        val spark = FakeModel(slidingWindow = 512, constantCacheBytes = sparkWindowCache)
        assertEquals(
            "Spark-X2.6's three reach the cap",
            spark.measure(16384, KvCacheType.F16).residentBytes + PromptCheckpoints.MAX_BYTES,
            plan(spark).residentBytes,
        )

        val dense = FakeModel()
        assertEquals("a dense cache keeps none", dense.measure(16384, KvCacheType.F16).residentBytes, plan(dense).residentBytes)
    }

    @Test
    fun `with checkpoints off no room is kept for them, as before checkpoints`() {
        val spark = FakeModel(slidingWindow = 512, constantCacheBytes = sparkWindowCache)
        val off = ContextPlanner.plan(spark::measure, plentyOfRam, tools(40), 500, checkpoints = false)!!
        assertEquals(
            "the load the dry runs measured and nothing more",
            spark.measure(off.nCtx, KvCacheType.F16).residentBytes,
            off.residentBytes,
        )
        val lfm3 = FakeModel(weightsBytes = 1_050_000_000L, f16CacheBytesPerToken = 6L * 2048, slidingWindow = 256, recurrent = true, constantCacheBytes = lfm3ConstantCache)
        val lfm3Off = ContextPlanner.plan(lfm3::measure, plentyOfRam, tools(40), 500, checkpoints = false)!!
        assertEquals(lfm3.measure(lfm3Off.nCtx, KvCacheType.F16).residentBytes, lfm3Off.residentBytes)
    }

    @Test
    fun `the room for checkpoints can cost a rung`() {
        // Free memory that holds the 16K load alone but not with the checkpoints' room: the guard
        // would refuse the checkpoints' memory later, so the plan takes 8K now.
        val model = FakeModel(slidingWindow = 512, constantCacheBytes = sparkWindowCache)
        val available = ramFor(model.measure(16384, KvCacheType.F16).residentBytes)
        val plan = plan(model, available)
        assertEquals(8192, plan.nCtx)
        assertEquals(MemoryGuard.Decision.Ok, MemoryGuard.decideMeasured(plan.residentBytes, available))
    }

    // when nothing fits --------------------------------------------------------------------

    @Test
    fun `when nothing fits, the smallest rung with the smallest cache is planned and the guard refuses it`() {
        val model = bigCacheModel()
        val available = 2_000_000_000L
        val plan = plan(model, available)
        assertEquals(4096, plan.nCtx)
        assertEquals(KvCacheType.Q8_0, plan.cacheTypeK)
        assertEquals(model.residentAt(4096, KvCacheType.Q8_0), plan.residentBytes)
        assertTrue(MemoryGuard.decideMeasured(plan.residentBytes, available) is MemoryGuard.Decision.TooLarge)

        assertEquals(KvCacheType.F16, plan(FakeModel(), available).cacheTypeK)
    }

    @Test
    fun `the guard never refuses a plan the planner thought fits`() {
        listOf(FakeModel(), bigCacheModel(), FakeModel(slidingWindow = 512)).forEach { model ->
            (1..40).map { it * 250_000_000L }.forEach { available ->
                val plan = plan(model, available)
                val accepted = MemoryGuard.decideMeasured(plan.residentBytes, available) == MemoryGuard.Decision.Ok
                val smallestPossible = plan.nCtx == 4096 &&
                    plan.residentBytes == minOf(model.residentAt(4096, KvCacheType.F16), model.residentAt(4096, plan.cacheTypeK))
                assertTrue("at $available: $plan", accepted || smallestPossible)
            }
        }
    }

    // tools ----------------------------------------------------------------------------------

    @Test
    fun `drops the most recently enabled tools first and names them`() {
        // A 4096 context cannot hold 40 tools at 700 bytes each.
        val plan = plan(FakeModel(nCtxTrain = 4096))
        assertTrue("some tools must be dropped", plan.droppedToolNames.isNotEmpty())
        assertTrue(
            "the last enabled tool goes first, the first enabled survives",
            plan.droppedToolNames.contains("tool_40") && !plan.droppedToolNames.contains("tool_1"),
        )
    }

    @Test
    fun `prefix-preserving drop policy - early large tool blocks later small ones`() {
        // One large tool enabled first, then several small tools. The large tool does not fit,
        // so all tools including later small ones are dropped, proving prefix-preserving
        // behaviour (not first-fit by size, which would keep the small ones).
        val largeFirst = listOf(
            ToolDeclaration("large_tool", 9000),
            ToolDeclaration("small_1", 100),
            ToolDeclaration("small_2", 100),
            ToolDeclaration("small_3", 100),
        )
        val plan = plan(FakeModel(nCtxTrain = 4096), tools = largeFirst)
        assertTrue(
            "all tools must be dropped since first tool does not fit",
            plan.droppedToolNames.containsAll(listOf("large_tool", "small_1", "small_2", "small_3")),
        )
    }

    @Test
    fun `the prompt budget always fits the planned context`() {
        // The LiteRT regression in one assertion: what we budget must fit what the
        // engine is given. Assert independently: the input part of the context must hold
        // both system prompt and all kept tools, next to the reply's reserve and the history
        // headroom.
        listOf(4096, 8192, 16384).forEach { trained ->
            val plan = plan(FakeModel(nCtxTrain = trained))
            assertEquals("planner must use the trained context at trained=$trained", trained, plan.nCtx)
            val keptToolBytes = tools(40)
                .filterNot { plan.droppedToolNames.contains(it.name) }
                .sumOf { it.jsonBytes }
            val reply = minOf(2048 + 256, (plan.nCtx * 0.35).toInt())
            val availableBytes = (plan.nCtx - reply - 750) * ContextPlanner.BYTES_PER_TOKEN
            assertTrue(
                "budget ${keptToolBytes + 500}b must fit ${availableBytes}b in ${plan.nCtx}t at trained=$trained",
                keptToolBytes + 500 <= availableBytes,
            )
        }
    }

    // maxContext / stepDown ---------------------------------------------------------------

    @Test
    fun `a context cap skips every rung above it`() {
        // Plenty of RAM would pick 16384; a model killed while loading at 16384 is capped at 8192.
        assertEquals(8192, plan(FakeModel(), maxContext = 8192).nCtx)
    }

    @Test
    fun `a cap below every rung keeps the smallest one`() {
        assertEquals(4096, plan(FakeModel(), tools = tools(4), maxContext = 2048).nCtx)
    }

    @Test
    fun `a cap from before the ladder shrank still applies`() {
        // Caps were stored when 32K was a rung.
        assertEquals(16384, plan(FakeModel(), maxContext = 32768).nCtx)
    }

    @Test
    fun `no cap plans exactly as before`() {
        assertEquals(plan(FakeModel()), plan(FakeModel(), maxContext = null))
    }

    @Test
    fun `stepDown goes one rung lower and stops at the smallest`() {
        assertEquals(16384, ContextPlanner.stepDown(32768))
        assertEquals(8192, ContextPlanner.stepDown(16384))
        assertEquals(4096, ContextPlanner.stepDown(8192))
        assertEquals(4096, ContextPlanner.stepDown(4096))
        // A model trained for less than the smallest rung keeps its own size.
        assertEquals(2048, ContextPlanner.stepDown(2048))
    }

    // the reply's reserve -------------------------------------------------------------------

    @Test
    fun `the reply keeps its cap and 256 more, never more than 35 percent of the context`() {
        assertEquals(2048 + 256, ContextPlanner.replyReserveTokens(16384, 2048))
        assertEquals("the cap the provider asks for when the assistant sets none", 2048 + 256, ContextPlanner.replyReserveTokens(16384))
        assertEquals(64 + 256, ContextPlanner.replyReserveTokens(16384, 64))
        assertEquals((4096 * 0.35).toInt(), ContextPlanner.replyReserveTokens(4096, 2048))
        assertEquals((16384 * 0.35).toInt(), ContextPlanner.replyReserveTokens(16384, Int.MAX_VALUE))
    }

    @Test
    fun `the input budget is the context less the reply's reserve and the history headroom`() {
        // Half of 16K went to a 2,048-token reply: the prompt could take only 7,442 tokens.
        assertEquals(16384 - 2304 - 750, ContextPlanner.inputTokenBudget(16384))
        assertEquals(4096 - 1433 - 750, ContextPlanner.inputTokenBudget(4096))
        assertEquals(4096 - 320 - 750, ContextPlanner.inputTokenBudget(4096, 64))
        assertEquals(ContextPlanner.inputTokenBudget(4096) * ContextPlanner.BYTES_PER_TOKEN, ContextPlanner.inputByteBudget(4096))
    }

    @Test
    fun `a prompt within the budget always leaves the reply its reserve`() {
        listOf(2048, 4096, 8192, 16384).forEach { nCtx ->
            listOf(null, 1, 64, 512, 2048, 8000, 1_000_000).forEach { reply ->
                val room = nCtx - ContextPlanner.inputTokenBudget(nCtx, reply)
                val wanted = minOf((reply ?: 2048).toLong() + 256, (nCtx * 0.35).toLong())
                assertTrue("at $nCtx for a reply of $reply: $room", room >= wanted)
            }
        }
    }

    // replanForRequest ---------------------------------------------------------------------

    @Test
    fun `replanForRequest reserves the system prompt plus exactly the tools that survived`() {
        val fortyTools = tools(40) // 700 bytes each; not all fit at nCtx 4096
        val request = ContextPlanner.replanForRequest(nCtx = 4096, tools = fortyTools, systemPromptBytes = 500)

        assertTrue("some tools must be dropped at this size", request.droppedToolNames.isNotEmpty())
        val keptBytes = fortyTools
            .filterNot { request.droppedToolNames.contains(it.name) }
            .sumOf { it.jsonBytes }
        assertEquals(500 + keptBytes, request.reservedInputBytes)
        assertEquals(ContextPlanner.DEFAULT_REPLY_TOKENS, request.replyTokens)
    }

    @Test
    fun `replanForRequest reserves nothing beyond the system prompt when no tools are given`() {
        val request = ContextPlanner.replanForRequest(nCtx = 8192, tools = emptyList(), systemPromptBytes = 500)
        assertEquals(500, request.reservedInputBytes)
        assertTrue(request.droppedToolNames.isEmpty())
    }

    @Test
    fun `a short reply leaves the tools more room`() {
        val forDefault = ContextPlanner.replanForRequest(4096, tools(40), 500)
        val forShort = ContextPlanner.replanForRequest(4096, tools(40), 500, replyTokens = 64)
        assertTrue(forShort.droppedToolNames.size < forDefault.droppedToolNames.size)
        assertEquals(64, forShort.replyTokens)
        assertEquals("the plan keeps the reply it was made for", 64, plan(FakeModel(), replyTokens = 64).replyTokens)
    }

    // MemoryMeasure ------------------------------------------------------------------------

    @Test
    fun `a dry run's report reads into a measure`() {
        val measure = MemoryMeasure.fromJson(
            """{"n_ctx":4096,"weights_bytes":2412137088,"cache_bytes":603979776,"compute_bytes":301989888,
               |"n_ctx_train":1048576,"sliding_window":512,"recurrent":false,"architecture":"spark2_5"}""".trimMargin(),
        )
        assertEquals(
            MemoryMeasure(4096, 2_412_137_088L, 603_979_776L, 301_989_888L, 1_048_576, 512, false, "spark2_5"),
            measure,
        )
        assertEquals(2_412_137_088L + 603_979_776L + 301_989_888L, measure.residentBytes)
        assertTrue("a sliding window is not dense", !measure.dense)
    }
}
