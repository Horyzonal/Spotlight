#!/usr/bin/env python3
"""Offline release payload and artifact checks; never uploads."""
import importlib.machinery
import importlib.util
import json
import os
import re
from pathlib import Path
import subprocess
import sys
import tempfile
from unittest.mock import patch
import zipfile

sys.dont_write_bytecode = True
root = Path(__file__).resolve().parents[2]
loader = importlib.machinery.SourceFileLoader("release", str(root / "scripts/release"))
spec = importlib.util.spec_from_loader(loader.name, loader)
release = importlib.util.module_from_spec(spec)
loader.exec_module(release)

with tempfile.TemporaryDirectory() as temp:
    base = Path(temp)
    (base / "targets").mkdir()
    targets = []
    for name in ("fabric-26.4", "forge-1.20.1", "neoforge-1.21.1"):
        directory = base / name
        directory.mkdir()
        minecraft = name.split("-", 1)[1]
        (directory / "gradle.properties").write_text("version=1.5.0\nminecraft_version=" + minecraft + "\n")
        targets.append({"id": name, "directory": name})
    (base / "targets/manifest.json").write_text(json.dumps(targets))
    subprocess.run(["git", "init", "--quiet", str(base)], check=True)
    git_env = dict(os.environ, GIT_EDITOR="true", GIT_AUTHOR_NAME="Release Check", GIT_AUTHOR_EMAIL="test@example.invalid",
                   GIT_COMMITTER_NAME="Release Check", GIT_COMMITTER_EMAIL="test@example.invalid")
    commit_notes = "Release 1.5.0\n\n- Improved palette\n- Unicode 雪; literal ${{ secrets.NOT_A_SECRET }}"
    subprocess.run(["git", "-C", str(base), "-c", "commit.gpgsign=false", "commit", "--quiet", "--allow-empty", "-m", commit_notes], env=git_env, check=True)
    with patch.object(release, "ROOT", base):
        release.metadata("fabric-26.4", "1.5.0", "release", "", create_tag=True)
        release.metadata("fabric-26.4", "1.5.0", "release", "", create_tag=True)
        release.metadata("fabric-26.4", "v1.5.0", "release", "", create_tag=True)
        assert release.metadata("fabric-26.4", "1.5.0", "release")[1]["changelog"] == commit_notes
        assert release.metadata("fabric-26.4", "1.5.0", "release", "")[1]["changelog"] == ""
        subprocess.run(["git", "-C", str(base), "update-ref", "refs/remotes/origin/main", "HEAD"], check=True)
        plan = release.release_plan("push", "refs/tags/1.5.0")
        assert plan["enabled"] == "true" and plan["matrix"]["target"] == [t["id"] for t in targets]
        assert release.release_plan("workflow_dispatch", "refs/heads/main", "forge-1.20.1", "1.5.0")["matrix"]["target"] == ["forge-1.20.1"]
        for ref in ("refs/heads/main", "refs/tags/2.0.0", "refs/tags/1.x.0", "refs/tags/1.5.0-beta", "refs/tags/1.2.3.4"):
            assert release.release_plan("push", ref)["enabled"] == "false", ref
        with patch.object(release, "metadata") as validate:
            assert release.release_plan("push", "refs/tags/1.99.999")["tag"] == "1.99.999"
            assert validate.call_count == len(targets)
        try:
            release.release_plan("workflow_dispatch", "refs/heads/other", "all", "1.5.0")
        except ValueError:
            pass
        else:
            raise AssertionError("Manual release accepted outside main")
        for target in targets:
            _, data, version = release.metadata(target["id"], "v1.5.0", "beta", "Changes\n雪")
            assert data["project_id"] == "hOhXtc7h" and data["environment"] == "client_only"
            assert data["changelog"] == "Changes\n雪"
            assert data["version_number"] == "1.5.0+" + target["id"]
            assert data["file_parts"] == [data["primary_file"]] == ["file"]
            expected = ["P7dR8mSH", "Ha28R6CL"] if target["id"].startswith("fabric-") else ["ordsPcFz"]
            assert [d["project_id"] for d in data["dependencies"]] == expected
            assert all(d["dependency_type"] == "required" for d in data["dependencies"])
            path = base / target["directory"] / "build/maven-verification/zone/hory/spotlight" / ("spotlight-" + target["id"]) / version / ("spotlight-" + target["id"] + "-" + version + ".jar")
            path.parent.mkdir(parents=True)
            with zipfile.ZipFile(path, "w") as jar:
                jar.writestr("zone/hory/spotlight/Test.class", b"test")
            assert release.artifact(target, version) == path
            body = release.multipart(data, path, "test-boundary")
            assert b'name="data"' in body and b'name="file"' in body
            assert body.endswith(b"\r\n--test-boundary--\r\n") and path.read_bytes() in body
        for tag in ("v2.0.0", "--help", "../main"):
            try:
                release.metadata("fabric-26.4", tag, "release", "")
            except ValueError:
                pass
            else:
                raise AssertionError(tag)
        try:
            release.metadata("unknown", "v1.5.0", "release", "")
        except ValueError:
            pass
        else:
            raise AssertionError("Unknown target accepted")
        subprocess.run(["git", "-C", str(base), "-c", "commit.gpgsign=false", "commit", "--quiet", "--allow-empty", "-m", "Another commit"], env=git_env, check=True)
        try:
            release.metadata("fabric-26.4", "1.5.0", "release", "", create_tag=True)
        except ValueError as error:
            assert "will not be moved" in str(error)
        else:
            raise AssertionError("Existing release tag moved")
workflow = (root / ".forgejo/workflows/release.yml").read_text()
inputs = workflow.split("    inputs:\n", 1)[1].split("\njobs:", 1)[0]
assert re.findall(r"^      (\w+):", inputs, re.MULTILINE) == ["target"]
assert "inputs.tag" not in workflow and "inputs.destination" not in workflow
assert "RELEASE_NOTES" not in workflow and "--changelog" not in workflow
for name in ("RELEASE_RUNNER", "RELEASE_TAG", "RELEASE_CHANNEL", "RELEASE_DESTINATION"):
    assert "vars." + name in workflow, name
assert '"$RELEASE_TARGET" assemble publishSpotlightPublicationToLocalVerificationRepository' in workflow
assert '"$RELEASE_TARGET" build ' not in workflow
publishing = next(line for line in workflow.splitlines() if 'scripts/dev ' in line and 'publishSpotlightPublicationToCodebergRepository' in line)
assert '--offline' not in publishing, 'Remote Maven publishing requires network access'
assert "tags:\n      - '1.*.*'" in workflow
assert "matrix: ${{ fromJSON(needs.plan.outputs.matrix) }}" in workflow
assert "max-parallel: 1" in workflow and "push-tag" not in workflow and "--create-tag" not in workflow
for java, condition in (("17", "matrix.target == 'forge-1.20.1'"),
                        ("21", "matrix.target == 'neoforge-1.21.1'"),
                        ("25", "matrix.target != 'forge-1.20.1'")):
    step = next(s for s in workflow.split("      - name:") if "id: java" + java + "\n" in s)
    assert "if: " + condition in step, java
for block in re.findall(r"        run: \|\n((?:          .*\n|\n)+)", workflow):
    subprocess.run(["bash", "-n"], input=block, text=True, check=True)
print("Release checks passed: metadata, dependencies, tags, staged JAR, multipart payload and workflow variables")
