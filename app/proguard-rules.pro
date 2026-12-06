-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Room instantiates its generated WorkManager database via Class.forName
# (<database package>.WorkDatabase_Impl). R8 otherwise prunes/renames it.
# Runtime regression: API33 x86_64 startup CI 47716221967 passed without R8
# and crashed before Application.onCreate in ALL minified variants.
# Keep this exact generated implementation, not entire dependency trees.
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
