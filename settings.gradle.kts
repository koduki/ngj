rootProject.name = "ngj"
include("compiler")
if (file("gradle-plugin").isDirectory) {
    include("gradle-plugin")
}
