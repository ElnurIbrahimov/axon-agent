package me.rerere.rikkahub.testsupport.chat

import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.jvm.internal.CoroutineStackFrame
import kotlin.reflect.full.declaredFunctions
import me.rerere.rikkahub.data.ai.GenerationLoop

/**
 * What the generation loop was told for the turn it is running: every argument of
 * [GenerationLoop.generateText], by parameter name. Nearly all of them have a default, so a caller
 * that forgets one still compiles and a rule is silently off; a test compares what a turn passed
 * with what the loop uses when it is told nothing ([leftOut]).
 *
 * The loop keeps its arguments in the object that runs one turn. A request goes out from inside that
 * object's own functions, so the provider finds it among its callers: a suspended function's frame
 * knows the object it belongs to. This names the loop and its parameters, never the code that calls it.
 */
internal object LoopArguments {

    /** The parameters a caller may leave out. */
    val optional: Set<String> by lazy {
        GenerationLoop::class.declaredFunctions.single { it.name == "generateText" }
            .parameters.filter { it.isOptional }.mapNotNullTo(LinkedHashSet()) { it.name }
    }

    /** Only from inside a request (the provider's own functions): the arguments of the turn that sends it. */
    suspend fun ofThisTurn(): Map<String, Any?> = suspendCoroutineUninterceptedOrReturn { caller -> read(caller) }

    private fun read(caller: Continuation<*>): Map<String, Any?> {
        val turn = generateSequence(caller as? CoroutineStackFrame) { it.callerFrame }.firstNotNullOfOrNull { frame ->
            frame.javaClass.declaredFields
                .firstOrNull { it.name == "this\$0" && it.type.name.startsWith(GenerationLoop::class.java.name + "\$") }
                ?.apply { isAccessible = true }
                ?.get(frame)
        } ?: error("no turn of the generation loop among the callers of this request")
        val fields = turn.javaClass.declaredFields.associateBy { it.name }
        return (optional + REQUIRED).associateWith { name ->
            val field = fields[KEPT_AS[name] ?: name] ?: error("the loop no longer keeps its argument $name")
            field.isAccessible = true
            field.get(turn)
        }
    }

    /**
     * The optional arguments that say in [turn] just what they say in [untold], a turn the loop ran
     * without being told any of them. A function counts as the same when both are the same one in the code.
     */
    fun leftOut(turn: Map<String, Any?>, untold: Map<String, Any?>): List<String> =
        optional.filter { name -> same(turn[name], untold[name]) }.sorted()

    private fun same(a: Any?, b: Any?): Boolean =
        if (a is Function<*> && b is Function<*>) a.javaClass == b.javaClass else a == b

    private val REQUIRED = setOf("settings", "model", "assistant")

    /** The one argument the loop keeps under another name (it grows during the turn). */
    private val KEPT_AS = mapOf("tokenBudgetBaseline" to "budgetBaseline")
}
