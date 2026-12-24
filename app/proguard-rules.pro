# org.json and OkHttp are used directly; nothing reflective to keep.
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Line numbers in crash reports, so they can be read back with the release's mapping file.
-keepattributes LineNumberTable,SourceFile
