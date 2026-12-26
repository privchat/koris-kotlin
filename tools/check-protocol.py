"""Compare the Kotlin constants and conformance cases with the pinned Koris protocol."""
from pathlib import Path
import re
import sys

sdk = Path(__file__).resolve().parents[1] / "src"
protocol = Path(sys.argv[1])
kotlin = (sdk / "nativeMain/kotlin/koris/Binary.kt").read_text()
vectors = (sdk / "nativeTest/kotlin/koris/BinaryTest.kt").read_text().split('"""')[1].strip()

def compare(label, server, client):
    if not server or server != client:
        raise SystemExit(f"{label} drift between Koris and Kotlin")

compare("vectors", (protocol / "vectors.tsv").read_text().strip(), vectors)
compare("operations",
        re.findall(r'(\w+) = (0x\w+) => "([^"]+)"', (protocol / "src/binary.rs").read_text()),
        re.findall(r'(\w+)\((0x\w+), "([^"]+)"\)', kotlin))
compare("fields",
        re.findall(r'(\d+) => "(\w+)"', (protocol / "src/fields.rs").read_text()),
        re.findall(r'(\d+) to "(\w+)"', kotlin))
for name in ["ErrorCode", "PushKind"]:
    rust_body = (protocol / "src/binary.rs").read_text().split(f"pub enum {name} {{")[1].split("}")[0]
    kotlin_body = kotlin.split(f"enum class {name}(")[1].split(";")[0]
    compare(name, re.findall(r"(\w+) = (\d+),", rust_body),
            re.findall(r"(\w+)\((\d+)\)", kotlin_body))
print("KORIS_BINARY_CONTRACT_OK")
