/*
 * Collie build settings for :app. They live here so app/build.gradle.kts stays close to Molly's.
 *
 * Settings that replace a value Molly's script sets are applied in finalizeDsl, after the app script has run, so the
 * app script can keep Molly's lines unchanged.
 */

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.signal.buildtools.CollieglotPins
import org.signal.buildtools.SpeechDogPins

// Publication migration gate: remove only with reviewed public native inputs and
// direct-source acceptance. The legacy operator route is retained in engineering.
val nativeAcceptanceFile = rootProject.file("build-inputs/native-publication.json")
val nativeAcceptanceText = if (nativeAcceptanceFile.isFile) nativeAcceptanceFile.readText() else ""
val nativeInputsAccepted = nativeAcceptanceText.contains("\"status\": \"ACCEPTED\"") &&
  nativeAcceptanceText.contains("\"evidence_sha256\": \"eb53b26fd01c271d68d56611d5b15a23b379825fcf18ac06269a7a8097e841d7\"")
if (!nativeInputsAccepted) {
  throw GradleException("Direct Android builds BLOCKED: accepted native publication evidence is absent or differs; see docs/BUILD.md")
}

// Release identity. The release-prep PR sets these in gradle.properties (docs/RELEASING.md).
val releaseVersionCode = providers.gradleProperty("releaseVersionCode")
val releaseVersionName = providers.gradleProperty("releaseVersionName")

val betaReleaseVersionCode = providers.gradleProperty("betaReleaseVersionCode")
val betaReleaseVersionName = providers.gradleProperty("betaReleaseVersionName")
val betaInstrumentation = providers.gradleProperty("collieBetaInstrumentation").map(String::toBoolean).getOrElse(false)

// Reproducible build identity: the commit time and revision are tracked properties, not read from Git.
val buildTimestamp = providers.gradleProperty("collieBuildTimestamp")
val buildRevision = providers.gradleProperty("collieBuildRevision")

val testShard = providers.gradleProperty("collieAppTestShard")
val testShards = providers.gradleProperty("collieAppTestShards")
val testForks = providers.gradleProperty("collieAppTestForks")
val testMaxHeap = providers.gradleProperty("collieAppTestMaxHeap")
val testWeightsFile = rootProject.layout.projectDirectory.file("tooling/ci/app-test-weights.properties")
val testWeightsText = providers.fileContents(testWeightsFile).asText.orElse("")
val isolatedPushTests = providers.gradleProperty("isolatedPushTests").isPresent
val imoTests = providers.gradleProperty("imoTests").isPresent
val collieReleasePrepared = providers.gradleProperty("collieReleasePrepared").map { it.toBoolean() }.orElse(false)
require(!collieReleasePrepared.get() || !betaInstrumentation) {
  "Prepared releases cannot use TrailBlazer development instrumentation or signing"
}

val collieglotDevSigner = providers.gradleProperty("collieglotDevSignerSha256").getOrElse("")
val collieglotDevVersion = providers.gradleProperty("collieglotDevMinimumVersion").getOrElse("")
val sha256 = Regex("[0-9a-f]{64}")
val collieglotReleaseText = providers.fileContents(rootProject.layout.projectDirectory.file("tooling/collieglot/release-pins.properties")).asText.orElse("").get()
val collieglotReleasePins = CollieglotPins.parse(collieglotReleaseText)
if (collieglotDevSigner.isNotEmpty() || collieglotDevVersion.isNotEmpty()) {
  require(
    betaInstrumentation &&
      sha256.matches(collieglotDevSigner) &&
      (collieglotDevVersion.isEmpty() || (collieglotDevVersion.toLongOrNull() ?: -1L) >= 0L)
  ) {
    "Collieglot development pins require collieBetaInstrumentation=true, a lowercase SHA-256 signer pin, and an optional non-negative minimum version"
  }
}
val collieglotDevPins = CollieglotPins.development(collieglotDevSigner, collieglotDevVersion)
val collieglotBetaPins = CollieglotPins.select(
  beta = true,
  instrumentation = betaInstrumentation,
  releasePrepared = collieReleasePrepared.get(),
  release = collieglotReleasePins,
  development = collieglotDevPins
)
val collieglotPackage = if (betaInstrumentation) "org.collieglot.translator.dev" else "org.collieglot.translator"
val speechDogDevSigner = providers.gradleProperty("speechDogDevSignerSha256").getOrElse("")
val speechDogDevVersion = providers.gradleProperty("speechDogDevMinimumVersion").getOrElse("")
val speechDogReleaseText = providers.fileContents(rootProject.layout.projectDirectory.file("tooling/speechdog/release-pins.properties")).asText.orElse("").get()
val speechDogReleasePins = SpeechDogPins.parse(speechDogReleaseText)
if (speechDogDevSigner.isNotEmpty() || speechDogDevVersion.isNotEmpty()) {
  require(
    betaInstrumentation &&
      sha256.matches(speechDogDevSigner) &&
      (speechDogDevVersion.isEmpty() || (speechDogDevVersion.toLongOrNull() ?: -1L) >= 0L)
  ) {
    "SpeechDog development pins require collieBetaInstrumentation=true, a signer SHA-256 pin, and an optional non-negative minimum version"
  }
}
val speechDogDevPins = SpeechDogPins.development(speechDogDevSigner, speechDogDevVersion)
val speechDogBetaPins = SpeechDogPins.select(beta = true, instrumentation = betaInstrumentation, release = speechDogReleasePins, development = speechDogDevPins)

pluginManager.withPlugin("com.android.application") {
  extensions.configure<ApplicationExtension> { buildTypes.create("beta") }
  extensions.getByType<ApplicationAndroidComponentsExtension>().finalizeDsl { android ->
    android.testBuildType = if (betaInstrumentation) "beta" else "debug"
    android.defaultConfig.buildConfigField("boolean", "TRAILBLAZER_BETA", "false")
    android.defaultConfig.buildConfigField("String", "COLLIEGLOT_PACKAGE", "\"\"")
    android.defaultConfig.buildConfigField("String", "COLLIEGLOT_SIGNER_SHA256", "\"\"")
    android.defaultConfig.buildConfigField("long", "COLLIEGLOT_MINIMUM_VERSION", "0L")
    android.defaultConfig.buildConfigField("String", "SPEECHDOG_SIGNER_SHA256", "\"\"")
    android.defaultConfig.buildConfigField("long", "SPEECHDOG_MINIMUM_VERSION", "0L")
    android.productFlavors.getByName("store").buildConfigField("boolean", "MANAGE_COLLIE_UPDATES", "false")
    android.productFlavors.getByName("website").buildConfigField("boolean", "MANAGE_COLLIE_UPDATES", "true")
    android.buildTypes.getByName("beta").apply {
      initWith(android.buildTypes.getByName("release"))
      matchingFallbacks += "release"
      if (betaInstrumentation) {
        signingConfig = android.signingConfigs.getByName("debug")
        isDebuggable = true
        isMinifyEnabled = false
        isShrinkResources = false
      }
      applicationIdSuffix = ".trailblazer"
      resValue("string", "app_name", "Collie TrailBlazer")
      resValue("string", "package_name", "im.collie.app.trailblazer")
      buildConfigField("String", "BACKUP_BASE_NAME", "\"Collie-TrailBlazer\"")
      buildConfigField("String", "FDROID_UPDATE_URL", "\"https://repo.collie.im/fdroid/repo\"")
      buildConfigField("boolean", "MANAGE_COLLIE_UPDATES", "true")
      buildConfigField("boolean", "TRAILBLAZER_BETA", "true")
      manifestPlaceholders["collieglotProviderPackage"] = collieglotPackage
      buildConfigField("String", "COLLIEGLOT_PACKAGE", "\"$collieglotPackage\"")
      buildConfigField("String", "COLLIEGLOT_SIGNER_SHA256", "\"${collieglotBetaPins.signer}\"")
      buildConfigField("long", "COLLIEGLOT_MINIMUM_VERSION", "${collieglotBetaPins.minimumVersion}L")
      buildConfigField("String", "SPEECHDOG_SIGNER_SHA256", "\"${speechDogBetaPins.signer}\"")
      buildConfigField("long", "SPEECHDOG_MINIMUM_VERSION", "${speechDogBetaPins.minimumVersion}L")
    }
    android.defaultConfig.apply {
      versionCode = releaseVersionCode.orNull?.toInt()
        ?.also { require(it > 177702) { "Release versionCode must exceed published RC1 and all later reservations" } }
        ?: versionCode
      // Source builds without a release identity are marked as unvalidated ports.
      versionName = releaseVersionName.orNull ?: "$versionName-port-unvalidated"

      buildConfigField("String", "FDROID_UPDATE_URL", "\"https://repo.collie.im/fdroid/repo\"")
      buildConfigField("long", "BUILD_TIMESTAMP_OR_ZERO", buildTimestamp.get() + "000L")
      buildConfigField("String", "GIT_HASH", "\"${buildRevision.get()}\"")
      buildConfigField("boolean", "COLLIE_RELEASE_PREPARED", collieReleasePrepared.get().toString())

      require(!isolatedPushTests || imoTests) {
        "isolatedPushTests requires imoTests so the isolated runner and package remain test-only"
      }
      testInstrumentationRunner = if (isolatedPushTests) {
        "org.thoughtcrime.securesms.testing.SignalTestRunner"
      } else if (imoTests) {
        "org.thoughtcrime.securesms.testing.incomingmessageobserver.IncomingMessageObserverTestRunner"
      } else {
        "org.thoughtcrime.securesms.testing.SignalTestRunner"
      }
    }

    android.buildTypes.getByName("debug").apply {
      // The IMO harness signs its synthetic messages with a publicly known test key.
      // Keep that trust root and package identity confined to an explicit debug test build.
      if (imoTests) {
        applicationIdSuffix = ".imo"
        buildConfigField("String[]", "UNIDENTIFIED_SENDER_TRUST_ROOTS", "new String[]{\"BVT/2gHqbrG1xzuIypLIOjFgMtihrMld1/5TGADL6Dhv\"}")
      }
      buildConfigField("String", "GIT_HASH", "\"abc123def456\"")
    }
  }

  extensions.getByType<ApplicationAndroidComponentsExtension>().apply {
  onVariants(selector().withBuildType("beta")) { variant ->
    variant.outputs.forEach { output ->
      output.versionCode.set(betaReleaseVersionCode.get().toInt())
      output.versionName.set(betaReleaseVersionName.get())
    }
    // Share the release stubs for debug-only screens.
    checkNotNull(variant.sources.kotlin).addStaticSourceDirectory("src/release/java")
    variant.packaging.jniLibs.excludes.add("**/libsignal_jni_testing.so")
    variant.androidResources.ignoreAssetsPatterns.add("libsignal-testing.md")
  }
  }

  // Unit tests run in CI shards with a bounded heap. CI also runs several test processes per shard.
  extensions.configure<ApplicationExtension> {
    testOptions.unitTests.all { task ->
      task.maxHeapSize = testMaxHeap.orNull?.takeIf { it.isNotBlank() } ?: "1g"
      task.outputs.doNotCacheIf("Unit test results must never be reused from cache") { true }
      testForks.orNull?.toInt()?.let { forks ->
        require(forks >= 1)
        task.maxParallelForks = forks
      }
      testShard.orNull?.toInt()?.let { shard ->
        val shardCount = testShards.orNull?.toInt() ?: 2
        require(shardCount >= 1)
        require(shard in 0 until shardCount)
        val rawWeights = testWeightsText.get()
        val parsedWeights = rawWeights.lineSequence()
          .map(String::trim)
          .filter { it.isNotEmpty() && !it.startsWith("#") }
          .mapNotNull { line ->
            val sep = line.indexOf('=')
            if (sep <= 0) null else {
              val key = line.substring(0, sep).trim()
              val weight = line.substring(sep + 1).trim().toIntOrNull()
              if (key.isNotEmpty() && weight != null && weight > 0) key to weight else null
            }
          }
          .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
          .toList()
        val loads = LongArray(shardCount)
        val lptShardByClass = HashMap<String, Int>(parsedWeights.size * 2)
        for ((classPath, weight) in parsedWeights) {
          var best = 0
          for (i in 1 until shardCount) {
            if (loads[i] < loads[best]) best = i
          }
          lptShardByClass[classPath] = best
          loads[best] += weight.toLong()
        }
        task.inputs.property("collieAppTestShard", shard)
        task.inputs.property("collieAppTestShards", shardCount)
        task.inputs.property("collieAppTestWeights", rawWeights.hashCode())
        task.include { element ->
          val className = element.relativePath.pathString.substringBefore('$').removeSuffix(".class")
          val assigned = lptShardByClass[className] ?: run {
            val h = className.hashCode()
            Math.floorMod(h xor (h ushr 16), shardCount)
          }
          element.isDirectory || assigned == shard
        }
      }
    }
  }
}
