rootProject.name = "yame"
include("compiler")
if (file("gradle-plugin").isDirectory) {
    include("gradle-plugin")
}
