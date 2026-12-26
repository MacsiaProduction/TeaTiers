"""Generate the Android offline table from https://www.unicode.org/Public/17.0.0/ucd/Unihan.zip."""
from collections import defaultdict
from hashlib import sha256
from pathlib import Path
import sys
import zipfile

source = Path(sys.argv[1])
if sha256(source.read_bytes()).hexdigest() != "f7a48b2b545acfaa77b2d607ae28747404ce02baefee16396c5d2d7a8ef34b5e":
    raise ValueError("Expected Unihan 17.0.0")
groups = defaultdict(list)
with zipfile.ZipFile(source) as archive, archive.open("Unihan_Readings.txt") as rows:
    for row in rows:
        if b"\tkMandarin\t" not in row:
            continue
        code, _, readings = row.decode().split("\t")
        point = int(code[2:], 16)
        if 0x3400 <= point <= 0x9FFF:
            groups[readings.split()[0]].append(chr(point))

output = Path(__file__).resolve().parents[1] / "app/src/main/resources/mandarin.txt"
output.write_text("".join(f"{key} {''.join(chars)}\n" for key, chars in sorted(groups.items())), encoding="utf-8")
