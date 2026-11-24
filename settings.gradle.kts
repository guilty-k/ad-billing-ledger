rootProject.name = "ad-billing-ledger"

include("contracts", "biller", "collector")

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
