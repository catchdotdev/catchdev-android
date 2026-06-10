# Public API, the manifest-declared Activity, and the XML-inflated DrawingView must
# survive the consuming app's R8/ProGuard pass.
-keep public class dev.catchdev.CatchDev { public *; }
-keep public class dev.catchdev.CatchDev$* { public *; }
-keep public interface dev.catchdev.** { *; }
-keep class dev.catchdev.ReporterActivity { *; }
-keep class dev.catchdev.DrawingView { *; }
