"""Blank signed QA desktop. No model input, prior application or live preview."""
from hashlib import sha256
from pathlib import Path


def source() -> str:
    path = Path(__file__).with_name("empty.tsx.inc")
    if path.is_symlink():
        raise RuntimeError("QA_FIXTURE_SYMLINK")
    data = path.read_bytes()
    if sha256(data).hexdigest() != "1e87ebbb32bc29339b18514ea397cd981161d7136253652391da85b497cc51be":
        raise RuntimeError("QA_FIXTURE_BASE_CHANGED")
    return data.decode("utf-8")


def mounted(folder: Path):
    """Use a new namespace, original signing checks and a fresh output directory."""
    import fixture
    return fixture.mounted(folder, empty=True)
