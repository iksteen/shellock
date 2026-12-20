# JNA and the generated UniFFI bindings look up classes and members by name.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class org.thegraveyard.shellock.core.** { *; }
-dontwarn java.awt.**
