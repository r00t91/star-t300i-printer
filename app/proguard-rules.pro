# ===== Regole ProGuard/R8 per StarPRNT SDK =====
# Il SDK usa reflection verso classi Android interne e callback; tenere tutto.
-keep class com.starmicronics.stario.** { *; }
-keep class com.starmicronics.starioextension.** { *; }
-keep interface com.starmicronics.starioextension.** { *; }
-dontwarn com.starmicronics.**
-dontwarn android.bluetooth.**
-dontwarn android.hardware.usb.**

# Le nostre API pubbliche usate dal PrintService non vanno rimosse
-keep class com.example.start300iprinter.printer.** { *; }
