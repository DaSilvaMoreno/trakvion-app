# Regras do R8 do Trakvion (Etapa 5.0, versão 1.0).
# O motor em C++ só expõe funções "external" de NativeBridge; as regras padrão do Android
# (-keepclasseswithmembernames ... native <methods>) já mantêm esses nomes. O C++ não chama o
# Kotlin de volta, então não há outras classes a manter por nome.
-keepclasseswithmembernames class com.matheus.trakvion.playback.NativeBridge { native <methods>; }
# Separação por IA: o C++ chama de volta SeparationProgress.progress(double) pelo nome.
-keepclasseswithmembernames class com.matheus.trakvion.separation.NativeSeparatorBridge { native <methods>; }
-keepclasseswithmembernames class com.matheus.trakvion.analysis.NativeStructureBridge { native <methods>; }
-keep interface com.matheus.trakvion.separation.SeparationProgress { boolean progress(double); }
-keep class * implements com.matheus.trakvion.separation.SeparationProgress { boolean progress(double); }

# Anúncio (Etapa 5.1): o kit do AdMob traz o WorkManager, que usa o Room. O Room cria o banco
# "WorkDatabase_Impl" por reflexão (pelo nome), e o R8 apagava esse construtor: o app fechava ao
# abrir com "Failed to create an instance of androidx.work.impl.WorkDatabase".
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class androidx.work.impl.** extends androidx.room.RoomDatabase { *; }
