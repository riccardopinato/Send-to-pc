-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Room instantiates the WorkManager database through Class.forName.
# Retain its generated implementation when R8 minifies slim/release builds.
# Regression evidence: Android emulator startup fails without this rule
# in https://github.com/riccardopinato/Send-to-pc/actions/runs/47716221967
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
