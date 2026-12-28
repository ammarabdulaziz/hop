# The code scanner finds these classes by name and creates them by reflection. Without their
# constructors, tapping "Scan code" crashes the release build.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
