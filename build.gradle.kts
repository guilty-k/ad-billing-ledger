plugins {
    kotlin("jvm") version "2.4.21" apply false
    kotlin("plugin.spring") version "2.4.21" apply false
    id("org.springframework.boot") version "4.2.0" apply false
    id("com.google.protobuf") version "0.10.1" apply false
}

allprojects {
    group = "adledger"
    version = "0.1.0"
}
