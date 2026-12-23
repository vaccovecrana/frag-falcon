plugins { id("io.vacco.oss.gitflow") version libs.versions.gitflowPl apply (false) }

subprojects {
  apply(plugin = "io.vacco.oss.gitflow")

  group = "io.vacco.ff"
  version = "1.1.7"

  configure<io.vacco.oss.gitflow.GsPluginProfileExtension> {
    orgConfigUrl("https://raw.githubusercontent.com/vaccovecrana/org-config/refs/heads/main/vacco-oss-java-25.json")
    addClasspathHell()
  }

  configure<io.vacco.cphell.ChPluginExtension> {
    resourceExclusions.add("module-info.class")
    resourceExclusions.add("LICENSE")
  }
}
