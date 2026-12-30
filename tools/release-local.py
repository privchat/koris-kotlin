"""Stage and check a signed Maven bundle locally. No remote publishing task."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile
import runpy

root = Path(__file__).resolve().parents[1]
stage = root / "build/staging"
version = "0.1.0"
name = "koris-kotlin"
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--verify-existing", action="store_true")
args = parser.parse_args()
gradle = [str(root / "gradlew"), "--offline", "--no-daemon"]
if not args.verify_existing:
    subprocess.run(gradle + ["-PkorisReleaseVersion=" + version, "checkSdkDependencies",
                            "macosArm64Test", "publishAllPublicationsToStagingRepository"],
                   cwd=root, check=True)
files = []
for suffix in ["", "-linuxx64", "-linuxarm64", "-macosarm64"]:
    artifact = name + suffix
    base = stage / "com/netonstream" / artifact / version
    extensions = [".pom", ".module", "-sources.jar", "-javadoc.jar"]
    extensions += [".klib"] if suffix else [".jar", "-kotlin-tooling-metadata.json"]
    if suffix == "-macosarm64":
        extensions.append("-metadata.jar")
    for ext in extensions:
        path = base / (artifact + "-" + version + ext)
        data = path.read_bytes()
        signature = path.with_name(path.name + ".asc")
        if not data or not signature.read_bytes().startswith(b"-----BEGIN PGP SIGNATURE-----"):
            raise ValueError(path)
        if ext == ".pom":
            pom = ET.fromstring(data)
            if [pom.findtext("{*}" + key) for key in ("groupId", "artifactId", "version")] != [
                    "com.netonstream", artifact, version]:
                raise ValueError(path)
        if ext == ".module":
            component = json.loads(data)["component"]
            if (component["group"], component["module"], component["version"]) != (
                    "com.netonstream", name, version):
                raise ValueError(path)
        files.extend([path, signature])
        for algo in ("sha256", "sha512", "sha1", "md5"):
            digest = path.with_name(path.name + "." + algo)
            if hashlib.new(algo, data).hexdigest() != digest.read_text().strip():
                raise ValueError(digest)
            files.append(digest)
with tempfile.TemporaryDirectory() as directory:
    project = Path(directory)
    (project / "settings.gradle.kts").write_text('rootProject.name="consumer"')
    (project / "build.gradle.kts").write_text("""
plugins { kotlin("multiplatform") version "2.5.0" }
repositories {
    exclusiveContent {
        forRepository { maven { url = uri(%s) } }
        filter { includeModuleByRegex("com[.]netonstream", "koris-kotlin(-linuxarm64|-linuxx64|-macosarm64)?") }
    }
    mavenCentral()
}
kotlin {
    macosArm64()
    linuxX64()
    linuxArm64()
    sourceSets.commonMain.dependencies { implementation("com.netonstream:koris-kotlin:%s") }
}
""" % (json.dumps(str(stage)), version))
    src = project / "src/commonMain/kotlin"
    src.mkdir(parents=True)
    (src / "Probe.kt").write_text("fun probe(client: koris.KorisClient, pins: List<String>) = koris.SpkiPins(pins)")
    subprocess.run(gradle + ["compileKotlinMacosArm64", "compileKotlinLinuxX64", "compileKotlinLinuxArm64"],
                   cwd=project, check=True)
bundle = root / "build" / f"{name}-{version}.zip"
with zipfile.ZipFile(bundle, "w", zipfile.ZIP_DEFLATED) as archive:
    for path in files:
        archive.write(path, path.relative_to(stage))
runpy.run_path(str(Path(__file__).with_name("central_quota.py")))["check"]([bundle], required=False)
print(bundle, hashlib.sha256(bundle.read_bytes()).hexdigest())
