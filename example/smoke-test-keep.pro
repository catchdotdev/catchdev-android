# For the `minified` build only, and only so the instrumented smoke test can run on it.
#
# An instrumented test runs inside the app's process and uses the app's copy of every library
# the two have in common. The app's own code calls very little of them, and R8 removes the
# rest, so what only the test and its runner call has to be kept. These are those libraries.
#
# Nothing here names dev.catchdev, and nothing may: what R8 does to the SDK in this build is
# decided by catchdev/consumer-rules.pro alone, as it is in a customer's build. If the reporter
# breaks here, the consumer rules are what to look at.
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class androidx.annotation.** { *; }
-keep class androidx.concurrent.futures.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.tracing.** { *; }
-keep class com.google.common.util.concurrent.ListenableFuture { *; }
