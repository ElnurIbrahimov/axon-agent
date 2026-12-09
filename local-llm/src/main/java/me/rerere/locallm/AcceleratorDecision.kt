package me.rerere.locallm

/**
 * A native GPU crash the launch sweep inferred from how an earlier process ended, stamped with
 * the runtime version and app build it happened under, when it happened, and the accelerator
 * that crashed.
 */
data class InferredGpuCrash(
    val sdkVersion: String,
    val appVersion: String,
    val atMs: Long,
    val accelerator: String,
) {
    fun encode(): String =
        listOf(sdkVersion, appVersion.replace('|', '/'), atMs.toString(), accelerator).joinToString("|")

    companion object {
        fun decode(raw: String?): InferredGpuCrash? {
            val parts = raw?.split('|') ?: return null
            if (parts.size != 4) return null
            val atMs = parts[2].toLongOrNull() ?: return null
            return InferredGpuCrash(parts[0], parts[1], atMs, parts[3])
        }
    }
}

/** Whether an on-device runtime runs on the CPU, and who or what decided it. */
data class CpuDecision(
    val forceCpu: Boolean,
    val source: Source,
    /** The crash behind a [Source.CRASH] decision. */
    val crash: InferredGpuCrash? = null,
) {
    enum class Source {
        /** The user's own switch in Settings. */
        USER,

        /** A native GPU crash detected at launch, under the runtime version in use now. */
        CRASH,

        /** Nobody chose and nothing crashed: [AcceleratorProbe.defaultForceCpu]. */
        DEVICE_DEFAULT,
    }

    companion object {
        /**
         * The user's CPU choice always wins. A GPU crash inferred under [currentSdkVersion] comes
         * next: choosing the GPU (the switch or "Try GPU again") clears the inferred crash, so one
         * that is still recorded happened after the user last chose the GPU, and going back to the
         * GPU on every launch would only crash again. Then the user's GPU choice, then the device
         * default. A crash recorded under another runtime version does not count: that version's
         * bugs are not this one's.
         */
        fun decide(
            userForceCpu: Boolean?,
            crash: InferredGpuCrash?,
            currentSdkVersion: String,
            defaultForceCpu: Boolean,
        ): CpuDecision {
            val current = crash?.takeIf { it.sdkVersion == currentSdkVersion }
            return when {
                userForceCpu == true -> CpuDecision(forceCpu = true, source = Source.USER)
                current != null -> CpuDecision(forceCpu = true, source = Source.CRASH, crash = current)
                userForceCpu == false -> CpuDecision(forceCpu = false, source = Source.USER)
                else -> CpuDecision(forceCpu = defaultForceCpu, source = Source.DEVICE_DEFAULT)
            }
        }
    }
}

/** The last in-process GPU start that failed and fell back to the CPU: when, and why. */
data class GpuInitFailure(val atMs: Long, val reason: String) {
    fun encode(): String = "$atMs|$reason"

    companion object {
        private const val MAX_REASON_CHARS = 200

        fun decode(raw: String?): GpuInitFailure? {
            if (raw == null) return null
            val bar = raw.indexOf('|')
            if (bar <= 0) return null
            val atMs = raw.substring(0, bar).toLongOrNull() ?: return null
            return GpuInitFailure(atMs, raw.substring(bar + 1))
        }

        /** One short line for the status text: the first non-blank line of [message], capped. */
        fun summarize(message: String): String =
            (message.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: message.trim())
                .take(MAX_REASON_CHARS)
    }
}

/**
 * What the settings tile and the Doctor say about the LiteRT accelerator, computed when read:
 * the decision, and what the last load actually ran on.
 */
data class AcceleratorStatus(
    val decision: CpuDecision,
    /** What the last load ran on. Display only: it is never passed back in as a preference. */
    val lastUsed: String?,
    val gpuInitFailure: GpuInitFailure?,
) {
    enum class Kind {
        /** The last load ran on the GPU. */
        GPU_IN_USE,

        /** The GPU is wanted and nothing has run on it since that changed. */
        GPU_NEXT_LOAD,
        CPU_USER,
        CPU_CRASH,
        CPU_DEFAULT,

        /** The GPU is wanted but did not start on the last load. */
        CPU_GPU_FAILED,
    }

    val kind: Kind
        get() = when {
            decision.forceCpu -> when (decision.source) {
                CpuDecision.Source.USER -> Kind.CPU_USER
                CpuDecision.Source.CRASH -> Kind.CPU_CRASH
                CpuDecision.Source.DEVICE_DEFAULT -> Kind.CPU_DEFAULT
            }
            lastUsed == "CPU" && gpuInitFailure != null -> Kind.CPU_GPU_FAILED
            lastUsed == "GPU" -> Kind.GPU_IN_USE
            else -> Kind.GPU_NEXT_LOAD
        }

    /** "Try GPU again" is offered whenever the CPU is in use and the user did not choose it. */
    val canRetryGpu: Boolean
        get() = kind == Kind.CPU_CRASH || kind == Kind.CPU_DEFAULT || kind == Kind.CPU_GPU_FAILED
}
