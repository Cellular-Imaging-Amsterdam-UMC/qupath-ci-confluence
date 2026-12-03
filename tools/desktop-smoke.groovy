import com.google.gson.JsonObject
import javafx.application.Platform
import javafx.scene.control.*
import javafx.stage.*
import qupath.lib.gui.QuPathGUI
import qupath.lib.gui.prefs.PathPrefs
import qupath.lib.projects.ProjectIO
import java.awt.image.BufferedImage
import java.nio.file.*
import java.util.concurrent.*

def profile = Path.of(System.getenv('CI_CONFLUENCE_PROFILE'))
PathPrefs.userPathProperty().set(profile.toString())
def fx = { Closure job ->
    def task = new FutureTask(job as Callable)
    Platform.runLater(task)
    task.get(25, TimeUnit.SECONDS)
}
def await = { String label, Closure read ->
    def deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35)
    def value
    while (!(value = fx(read)) && System.nanoTime() < deadline) Thread.sleep(25)
    assert value : label
    value
}
def window = { String title -> Window.windows.find { it instanceof Stage && it.showing && it.title == title } }
def button = { Stage stage, String text -> stage.scene.root.lookupAll('.button').find { it instanceof Button && it.text == text } }
def boot = new FutureTask({ Platform.setImplicitExit(false); QuPathGUI.createInstance(new Stage()) } as Callable)
Platform.startup(boot)
try {
    def gui = boot.get(35, TimeUnit.SECONDS)
    def loader = QuPathGUI.extensionCatalogManager.extensionClassLoader
    def skillClass = Class.forName('qupath.ext.cimcp.Skills', true, loader)
    def call = skillClass.getDeclaredMethod('call', String, JsonObject); call.accessible = true
    def skills = call.invoke(null, 'ci_list_skills', new JsonObject()).asJsonArray
    assert skills.any { it.asJsonObject.get('name').asString == 'qupath-ci-confluence' }
    def args = new JsonObject(); args.addProperty('name', 'qupath-ci-confluence')
    def content = call.invoke(null, 'ci_read_skill', args).asJsonObject.get('content').asString
    assert content.contains('CONFLUENCE') && content.contains('confluence_wells')

    def project = ProjectIO.loadProject(Path.of(System.getenv('CI_CONFLUENCE_PROJECT')).toUri(), BufferedImage)
    fx {
        gui.stage.width = 1350; gui.stage.height = 880; gui.stage.show()
        gui.setProject(project)
        gui.viewer.setImageData(project.imageList.first().readImageData())
    }
    Platform.runLater({ gui.getMenu('Extensions>CI Workflow', false).items.find { it.text.startsWith('Open Workflow') }.fire() } as Runnable)
    def graph = await('CI Confluence in the workflow palette') {
        def stages = Window.windows.findAll { it instanceof Stage && it.showing && it.title.startsWith('CI Workflow') }
        stages.find { stage ->
            def view = stage.scene?.lookup('.web-view')
            view != null && view.engine.executeScript("document.getElementById('palette')?.textContent?.includes('CI Confluence') || false")
        }
    }
    fx { graph.close() }

    Platform.runLater({ gui.getMenu('Extensions>CI Confluence', false).items.find { it.text.startsWith('Measure confluence') }.fire() } as Runnable)
    def settings = await('standalone settings open') { window('CI Confluence') }
    fx { assert button(settings, 'Preview'); button(settings, 'Preview').fire() }
    await('preview measures the real image') { settings.scene.root.lookupAll('.label').any { it.text.contains('% covered') } }
    fx { button(settings, 'Run measurement').fire() }
    def results = await('interactive report opens') { window('CI Confluence results') }
    await('report contains curve, heatmap and overlays') {
        def browser = results.scene.lookup('.web-view')
        browser && browser.engine.executeScript("!!document.querySelector('#curves svg') && !!document.querySelector('#heat td') && document.querySelectorAll('#overlays img').length == 3 && document.getElementById('summary').textContent.includes('7 measured frames')")
    }
    fx { results.close(); gui.stage.hide() }
    Thread.sleep(220)
    println 'CI_CONFLUENCE_NATIVE_UI_WORKFLOW_PALETTE_AND_MCP_SKILL_OK'
    System.exit(0)
} catch (Throwable problem) {
    problem.printStackTrace(); System.exit(1)
}
