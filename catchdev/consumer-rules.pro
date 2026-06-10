# Public API, the manifest-declared Activity, and the XML-inflated DrawingView must
# survive the consuming app's R8/ProGuard pass.
-keep public class dev.catch.catchdev.CatchDev { public *; }
-keep public class dev.catch.catchdev.CatchDev$* { public *; }
-keep public interface dev.catch.catchdev.** { *; }
-keep class dev.catch.catchdev.ReporterActivity { *; }
-keep class dev.catch.catchdev.DrawingView { *; }
