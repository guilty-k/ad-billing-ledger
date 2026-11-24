import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    `java-library`
    id("com.google.protobuf")
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    api(platform(SpringBootPlugin.BOM_COORDINATES))
    api("com.google.protobuf:protobuf-java")
    api("io.grpc:grpc-protobuf")
    api("io.grpc:grpc-stub")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    testImplementation("org.assertj:assertj-core")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// 버전은 Spring Boot BOM이 관리하는 값과 맞춘다.
val protobufVersion = "4.36.2"
val grpcVersion = "1.84.1"

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:$protobufVersion" }
    plugins {
        create("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:$grpcVersion" }
    }
    generateProtoTasks {
        all().forEach { task ->
            task.plugins { create("grpc") }
            // 호환성 검사(buf breaking, 골든 테스트)에 쓰는 descriptor set
            task.generateDescriptorSet = true
            task.descriptorSetOptions.includeImports = true
        }
    }
}

tasks.test { useJUnitPlatform() }

// 계약을 바꾸기 전에 현재 스키마를 기준선으로 고정한다.
//   ./gradlew :contracts:freezeContract -Pname=0001-initial
// - baseline/<name>.desc : 그 시점의 descriptor set (필드 번호·타입 비교용)
// - golden/<name>.*.binpb : 그 시점 스키마로 직렬화한 바이트 (실제 역직렬화 검증용)
val freezeContract by tasks.registering(JavaExec::class) {
    val contractName = providers.gradleProperty("name")
    dependsOn("generateProto", "testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass = "adledger.contracts.GoldenFixtures"
    val goldenDir = layout.projectDirectory.dir("src/test/resources/golden")
    val baselineDir = layout.projectDirectory.dir("src/test/resources/baseline")
    val descriptor = layout.buildDirectory.file("generated/sources/proto/main/descriptor_set.desc")
    argumentProviders.add(CommandLineArgumentProvider { listOf(goldenDir.asFile.path, contractName.get()) })
    doLast {
        val target = baselineDir.file("${contractName.get()}.desc").asFile
        check(!target.exists()) { "이미 고정된 기준선은 덮어쓰지 않는다: $target" }
        descriptor.get().asFile.copyTo(target)
    }
}
