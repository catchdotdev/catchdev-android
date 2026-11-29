# For R8's pass over the smoke test's own APK, which it gets because the app it tests is
# minified. Nothing here reaches the app.

# An annotation library the test tools bring along names a compiler class Android doesn't have.
-dontwarn javax.lang.model.element.Modifier
