# Keep BouncyCastle + apksig (reflection-heavy)
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-keep class com.android.apksig.** { *; }
-dontwarn com.android.apksig.**
