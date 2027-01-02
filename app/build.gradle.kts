import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android") version "2.0.21"
    id("com.google.devtools.ksp") version "2.0.21-1.0.27"
}

/*
  * Firma de release.
  *
  * Hasta ahora no habia ninguna, asi que assembleRelease dejaba el APK sin
  * firmar y cada quien lo firmaba por su cuenta. Eso es lo que hace que una
  * cabina pierda su activacion: Android solo actualiza por encima cuando la
  * firma coincide, y si no coincide la unica salida es desinstalar e
  * instalar, lo que borra el sandbox entero -- token, serie y ajustes de
  * VideoLoop incluidos.
  *
  * Los datos del keystore se leen de keystore.properties, que no va al
  * repositorio. Si el archivo no esta, la compilacion sigue funcionando
  * igual que antes y el APK sale sin firmar: esto no rompe a nadie, solo
  * hace que firmar siempre con la misma llave sea lo facil.
  */
val archivoFirma = rootProject.file("keystore.properties")
val datosFirma = Properties().apply {
    if (archivoFirma.exists()) archivoFirma.inputStream().use { load(it) }
}

android {
    namespace = "com.sybi.mosi"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.sybi.mosi"
        minSdk = 25
        targetSdk = 34
        versionCode = 111
        versionName = "1.1.11"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (archivoFirma.exists()) {
            create("release") {
                storeFile = rootProject.file(datosFirma.getProperty("storeFile"))
                storePassword = datosFirma.getProperty("storePassword")
                keyAlias = datosFirma.getProperty("keyAlias")
                keyPassword = datosFirma.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        isCoreLibraryDesugaringEnabled = true
    }

    packagingOptions {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            // JavaMail (android-mail/android-activation) trae metadatos META-INF duplicados
            // que chocan al empaquetar. Los de licencia no son funcionales -> se excluyen;
            // los de registro de JavaMail (providers/mailcap) SÍ hacen falta en runtime, así
            // que se toma uno de los duplicados (pickFirsts) en vez de excluirlos.
            excludes += setOf(
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE.txt",
                "META-INF/LICENSE.md",
                "META-INF/NOTICE.md",
                "META-INF/LICENSE",
                "META-INF/NOTICE",
                "META-INF/DEPENDENCIES"
            )
            pickFirsts += setOf(
                "META-INF/javamail.providers",
                "META-INF/javamail.address.map",
                "META-INF/javamail.default.providers",
                "META-INF/javamail.default.address.map",
                "META-INF/mailcap"
            )
        }
    }


}

// --- SOLUCIÓN CON JVM TOOLCHAIN (Pide que uses Java 11 para todo) ---
kotlin {
    jvmToolchain(11)
}
// --------------------------------------------------------------------

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("de.hdodenhof:circleimageview:3.1.0")
    implementation("com.google.mlkit:face-detection:16.1.6")
    implementation(files("libs\\SDK_I6_v1.0.aar"))
    implementation("org.greenrobot:eventbus:3.3.1")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("com.google.android.material:material:1.9.0")

    implementation("androidx.browser:browser:1.6.0")
    // WebViewAssetLoader: sirve el motor de video de telemedicina desde assets con origen https
    implementation("androidx.webkit:webkit:1.8.0")

    // CameraX: NO se usa. La captura de la app es Camera2 (helpers/Camera2Helper), que es lo que
    // funciona con las cámaras USB de los quioscos. Las cinco dependencias estaban aquí sin que
    // ninguna clase las importara, y tener las dos APIs delante fue el origen del fallo que se
    // arregla en este mismo cambio: se soltaba CameraX creyendo que se soltaba la cámara.
    // Si algún día hiciera falta PreviewView o grabación de vídeo, se vuelven a añadir.
    // ML Kit Face Detection
    implementation("com.google.mlkit:face-detection:16.1.7")

    implementation("fr.bmartel:jspeedtest:1.32.1")


    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")

    implementation("androidx.localbroadcastmanager:localbroadcastmanager:1.1.0")

    implementation("com.squareup.retrofit2:retrofit:2.9.0")
    implementation("com.squareup.retrofit2:converter-gson:2.9.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.11.0")

    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // WorkManager para tareas en segundo plano (telemetría y sync)
    implementation("androidx.work:work-runtime-ktx:2.9.0")

    // Coil para cargar imágenes PNG, JPG, WEBP y SVG
    implementation("io.coil-kt:coil:2.6.0")
    implementation("io.coil-kt:coil-svg:2.6.0")

    // ZXing para generación de códigos QR en impresoras térmicas
    implementation("com.google.zxing:core:3.5.3")

    // Palette para extraer colores dominantes del logo (modo multicolor)
    implementation("androidx.palette:palette-ktx:1.0.0")

    // JavaMail (versión Android) para enviar el informe por correo vía SMTP directo
    implementation("com.sun.mail:android-mail:1.6.7")
    implementation("com.sun.mail:android-activation:1.6.7")

    // Cifrado en reposo de la contraseña SMTP (llave en el Android Keystore del equipo)
    implementation("androidx.security:security-crypto:1.0.0")

    implementation("com.google.mediapipe:tasks-vision:0.10.18")
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    implementation("org.tensorflow:tensorflow-lite-support:0.4.4")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}
