# RikkaHub release rules.
#
# Security round - strip content-bearing debug logging from release builds. The flagged
# call sites are already gated on Logging.isDebugLoggingEnabled() (false in release);
# this additionally removes the calls entirely so nothing that forgets the gate can
# print user content into release logcat. Warnings and errors are kept for diagnostics.

-assumenosideeffects class android.util.Log {
    public static *** v(...);
    public static *** d(...);
    public static *** i(...);
}
