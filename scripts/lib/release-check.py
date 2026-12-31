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
import io
import urllib.error
from unittest.mock import MagicMock, patch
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
        response = MagicMock()
        response.__enter__.return_value.status = 201
        with patch.object(release.urllib.request, "urlopen", return_value=response) as send:
            for target in targets:
                release.link_codeberg(target["id"], "test-token")
                req = send.call_args.args[0]
                assert req.full_url == "https://codeberg.org/api/v1/packages/horyzon/maven/zone.hory.spotlight%3Aspotlight-" + target["id"] + "/-/link/Spotlight"
                assert req.get_method() == "POST" and req.data == b""
                assert req.get_header("Authorization") == "token test-token"
            release.link_codeberg(targets[0]["id"], "test-token")
            assert send.call_count == len(targets) + 1
            for target, token in (("unknown", "test-token"), (targets[0]["id"], "")):
                try:
                    release.link_codeberg(target, token)
                except ValueError:
                    pass
                else:
                    raise AssertionError("Invalid package link accepted")
            assert send.call_count == len(targets) + 1
        for repository, succeeds in (({"full_name": "horyzon/Spotlight"}, True),
                                     ({"full_name": "horyzon/Other"}, False), (None, False)):
            error = urllib.error.HTTPError("https://codeberg.org", 400, "Bad Request", {}, io.BytesIO(b"invalid argument"))
            verify = MagicMock()
            verify.__enter__.return_value.read.return_value = json.dumps([{
                "name": "zone.hory.spotlight:spotlight-" + targets[0]["id"],
                "type": "maven", "repository": repository
            }]).encode()
            with patch.object(release.urllib.request, "urlopen", side_effect=[error, verify]):
                try:
                    release.link_codeberg(targets[0]["id"], "test-token")
                except RuntimeError:
                    assert not succeeds
                else:
                    assert succeeds
        staged = base / targets[0]["directory"] / "build/maven-verification/zone/hory/spotlight/spotlight-fabric-26.4/1.5.0"
        staged.mkdir(parents=True)
        for extension in ("jar", "pom"):
            (staged / ("spotlight-fabric-26.4-1.5.0." + extension)).write_bytes(extension.encode())
        remote = {}
        uploads = []
        def maven_send(req, timeout):
            response = MagicMock()
            name = req.full_url.rsplit("/", 1)[1]
            if req.get_method() == "PUT":
                uploads.append(name)
                remote[name] = req.data
            elif name not in remote:
                raise urllib.error.HTTPError(req.full_url, 404, "Not Found", {}, io.BytesIO())
            response.__enter__.return_value.read.return_value = remote.get(name)
            return response
        with patch.object(release.urllib.request, "urlopen", side_effect=maven_send):
            release.publish_codeberg_maven(targets[0]["id"], "1.5.0", "test-token")
            assert len(uploads) == 10
            uploads.clear()
            release.publish_codeberg_maven(targets[0]["id"], "1.5.0", "test-token")
            assert not uploads
            del remote["spotlight-fabric-26.4-1.5.0.pom.sha512"]
            release.publish_codeberg_maven(targets[0]["id"], "1.5.0", "test-token")
            assert uploads == ["spotlight-fabric-26.4-1.5.0.pom.sha512"]
            uploads.clear()
            remote["spotlight-fabric-26.4-1.5.0.jar"] = b"different"
            try:
                release.publish_codeberg_maven(targets[0]["id"], "1.5.0", "test-token")
            except ValueError as failure:
                assert "differs" in str(failure)
            else:
                raise AssertionError("Different published JAR accepted")
            assert not uploads
        error = urllib.error.HTTPError("https://codeberg.org", 403, "Forbidden", {}, io.BytesIO(b"test-token denied"))
        with patch.object(release.urllib.request, "urlopen", side_effect=error):
            try:
                release.link_codeberg(targets[0]["id"], "test-token")
            except RuntimeError as failure:
                assert "403" in str(failure) and "test-token" not in str(failure)
            else:
                raise AssertionError("Package linking failure ignored")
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
            path.parent.mkdir(parents=True, exist_ok=True)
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
with tempfile.TemporaryDirectory() as temp:
    path = Path(temp) / "spotlight-fabric-26.4-1.5.0.jar"
    path.write_bytes(b"release fixture")
    for channel in ("release", "beta", "alpha"):
        data = {"changelog": "Commit notes\n雪", "version_type": channel}
        uploaded = []
        def api(route, token, body=None, content_type="application/json", missing_ok=False):
            assert token == "test-token"
            if route == "/releases/tags/1.5.0":
                assert missing_ok
                return None
            if route == "/releases":
                payload = json.loads(body)
                assert payload == {"tag_name": "1.5.0", "name": "Spotlight 1.5.0", "body": data["changelog"],
                                   "draft": False, "prerelease": channel != "release"}
                return {"id": 123, "draft": False, "prerelease": payload["prerelease"]}
            if route == "/releases/123/assets":
                return []
            assert route.startswith("/releases/123/assets?name=")
            assert content_type == "application/octet-stream"
            uploaded.append((release.urllib.parse.parse_qs(release.urllib.parse.urlsplit(route).query)["name"][0], body))
            return {}
        with patch.object(release, "codeberg_request", side_effect=api):
            release.publish_codeberg_release(path, "1.5.0", "1.5.0", data, "test-token")
        assert uploaded == [(path.name, path.read_bytes())]
    data = {"changelog": "Notes", "version_type": "release"}
    asset = {"name": path.name, "size": path.stat().st_size,
             "browser_download_url": "https://codeberg.org/horyzon/Spotlight/releases/download/1.5.0/" + path.name}
    with patch.object(release, "codeberg_request", side_effect=[{"id": 123, "draft": False, "prerelease": False}, [asset]]) as api, \
            patch.object(release, "verify_codeberg_asset") as verify:
        release.publish_codeberg_release(path, "1.5.0", "1.5.0", data, "test-token")
        verify.assert_called_once_with(asset, path.read_bytes())
        assert api.call_count == 2  # Complete retry makes no writes.
    other = dict(asset, name="another.jar")
    checksum = ("a" * 64 + "  another.jar\n" + "b" * 64 + "  " + path.name + "\n").encode()
    summary = {"id": 456, "name": "sha256.txt"}
    for existing, digest, calls in (([], None, 3), ([summary], "old", 4),
                                    ([summary], release.hashlib.sha256(checksum).hexdigest(), 2)):
        results = [{"id": 123}, [asset, other] + existing]
        if calls == 4:
            results.append(None)
        if calls > 2:
            results.append({})
        with patch.object(release, "codeberg_request", side_effect=results) as api, \
                patch.object(release, "codeberg_asset_digest", side_effect=["a" * 64, "b" * 64] + ([digest] if existing else [])):
            release.publish_codeberg_checksums("1.5.0", "test-token")
            assert api.call_count == calls
            if calls > 2:
                assert api.call_args.args == ("/releases/123/assets?name=sha256.txt", "test-token", checksum, "application/octet-stream")
            if calls == 4:
                assert api.call_args_list[2].kwargs == {"method": "DELETE"}
                assert api.call_args_list[2].args[0] == "/releases/123/assets/456"
    for assets in ([], [asset, asset], [dict(asset, name="unsafe\n.jar")], [asset, summary, summary]):
        with patch.object(release, "codeberg_request", side_effect=[{"id": 123}, assets]) as api, \
                patch.object(release, "codeberg_asset_digest", return_value="a" * 64):
            try:
                release.publish_codeberg_checksums("1.5.0", "test-token")
            except ValueError:
                pass
            else:
                raise AssertionError("Invalid checksum manifest accepted")
            assert api.call_count == 2
    with patch.object(release, "codeberg_request", side_effect=[{"id": 123}, [asset, summary]]) as api, \
            patch.object(release, "codeberg_asset_digest", side_effect=OSError("Download failed")):
        try:
            release.publish_codeberg_checksums("1.5.0", "test-token")
        except OSError:
            pass
        else:
            raise AssertionError("Failed download ignored")
        assert api.call_count == 2  # Preserve previous summary if hashing fails.
    with patch.object(release, "codeberg_request", side_effect=[{"id": 123, "draft": False, "prerelease": False}, [asset, asset]]) as api:
        try:
            release.publish_codeberg_release(path, "1.5.0", "1.5.0", data, "test-token")
        except ValueError:
            pass
        else:
            raise AssertionError("Duplicate attachments accepted")
        assert api.call_count == 2
    for contents, succeeds in ((path.read_bytes(), True), (b"x" * path.stat().st_size, False), (b"too short", False), (b"x" * 100, False)):
        with patch.object(release.urllib.request, "urlopen", return_value=io.BytesIO(contents)) as download:
            try:
                release.verify_codeberg_asset(asset, path.read_bytes())
            except ValueError:
                assert not succeeds
            else:
                assert succeeds
            assert download.call_args.args[0].get_header("Authorization") is None
    with patch.object(release.urllib.request, "urlopen") as download:
        try:
            release.verify_codeberg_asset(dict(asset, browser_download_url="https://example.invalid/file.jar"), path.read_bytes())
        except ValueError:
            pass
        else:
            raise AssertionError("Untrusted asset URL accepted")
        download.assert_not_called()
    for existing in ({"id": 123, "draft": True, "prerelease": False}, {"id": 123, "draft": False, "prerelease": True}):
        with patch.object(release, "codeberg_request", return_value=existing) as api:
            try:
                release.publish_codeberg_release(path, "1.5.0", "1.5.0", data, "test-token")
            except ValueError:
                pass
            else:
                raise AssertionError("Existing release channel/draft overwritten")
            assert api.call_count == 1
    with patch.object(release, "codeberg_request") as api:
        try:
            release.publish_codeberg_release(path, "1.5.0", "1.5.0", data, "")
        except ValueError:
            pass
        else:
            raise AssertionError("Missing Codeberg token accepted")
        api.assert_not_called()
    for code in (403, 404, 500):
        error = urllib.error.HTTPError("https://codeberg.org", code, "Error", {}, io.BytesIO(b"test-token denied"))
        with patch.object(release.urllib.request, "urlopen", side_effect=error):
            try:
                release.codeberg_request("/releases/tags/1.5.0", "test-token", missing_ok=True)
            except RuntimeError as failure:
                assert code != 404 and "test-token" not in str(failure)
            else:
                assert code == 404
publication = (root / "gradle/publishing.gradle").read_text()
assert 'def artifactName = "spotlight-${target.id}"' in publication
assert "targets/manifest.json" in publication
workflow = (root / ".forgejo/workflows/release.yml").read_text()
assert 'cp .release-tooling/gradle/publishing.gradle gradle/publishing.gradle' in workflow
inputs = workflow.split("    inputs:\n", 1)[1].split("\njobs:", 1)[0]
assert re.findall(r"^      (\w+):", inputs, re.MULTILINE) == ["target"]
assert "inputs.tag" not in workflow and "inputs.destination" not in workflow
assert "RELEASE_NOTES" not in workflow and "--changelog" not in workflow
for name in ("RELEASE_RUNNER", "RELEASE_TAG", "RELEASE_CHANNEL", "RELEASE_DESTINATION"):
    assert "vars." + name in workflow, name
assert '"$RELEASE_TARGET" assemble publishSpotlightPublicationToLocalVerificationRepository' in workflow
assert '"$RELEASE_TARGET" build ' not in workflow
assert 'publishSpotlightPublicationToLocalVerificationRepository --build-cache ' in workflow
assert 'GRADLE_USER_HOME: ${{ forgejo.workspace }}/.gradle-user-home' in workflow
restore = next(step for step in workflow.split("      - name:") if step.startswith(" Restore Gradle dependencies and task cache\n"))
save = next(step for step in workflow.split("      - name:") if step.startswith(" Save Gradle dependencies and task cache\n"))
for step in (restore, save):
    assert 'continue-on-error: true' in step and 'timeout-minutes: 2' in step
    assert '.gradle-user-home/caches' in step and '.gradle-user-home/wrapper' in step
    assert 'targets/${{ matrix.target }}/.gradle/loom-cache' in step
    assert 'secrets.' not in step and 'maven-verification' not in step
assert 'release-gradle-v1-${{ runner.os }}-${{ runner.arch }}-${{ matrix.target }}-' in restore
assert 'hashFiles(' in restore and '${{ forgejo.sha }}' in restore
assert workflow.index('Save Gradle dependencies and task cache') < workflow.index('Publish Codeberg repository release')
publishing = next(line for line in workflow.splitlines() if 'python3 scripts/release codeberg-maven ' in line)
assert '--offline' not in publishing, 'Remote Maven publishing requires network access'
assert workflow.index('python3 scripts/release link-codeberg --target="$RELEASE_TARGET"') > workflow.index(publishing)
release_step = next(step for step in workflow.split("      - name:") if step.startswith(" Publish Codeberg repository release\n"))
assert "if: env.RELEASE_DESTINATION == 'both' || env.RELEASE_DESTINATION == 'codeberg'" in release_step
assert 'python3 scripts/release codeberg-release --target="$RELEASE_TARGET" --tag="$RELEASE_TAG" --channel="$RELEASE_CHANNEL"' in release_step
assert "secrets.CODEBERG_TOKEN" in release_step
assert 'needs: [plan, release]' in workflow
assert 'always() && !cancelled()' in workflow
assert 'python3 scripts/release codeberg-checksums --tag="$RELEASE_TAG"' in workflow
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
print("Release checks passed: metadata, dependencies, tags, staged JAR, multipart payload, Codeberg package linking, repository releases/retries/checksums and workflow variables")
