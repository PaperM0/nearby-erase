# The app has no reflection-based serialization. Keep the entry activity and
# default Android rules only; R8 can shrink the rest safely.
-keep class com.papermo.nearbyerase.MainActivity { *; }
