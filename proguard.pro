# R8 rules for RELEASE=1 builds: drop unused code and optimize, but keep every name.

# Android creates these by the names in AndroidManifest.xml.
-keep public class app.uchikado.Launcher { public <init>(); }
-keep public class app.uchikado.Back { public <init>(); }
-keep public class app.uchikado.MediaNotifications { public <init>(); }

# Names and line numbers stay, so a stack trace reads like the source.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
