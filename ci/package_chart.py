"""Package a chart of this repository and publish it to oan-helm, like oan_a2c_service and its gateway.

PUBLISH_CHART picks the chart (default leads-api):
    leads-api           helm/leads-api, with the images this build deployed (release leads-api)
    oan-leads-gateway   apisix/k8s, the APISIX routes (release leads-gateway); it has no images to pin

oan-helm repository/<channel>/ holds the Helm repositories Rancher lists (oan-staging = repository/staging/ on
main). The Jenkins stage "Publish chart" runs this on develop and staging builds, after a successful Helm deploy
into namespace leads, so a published chart is always one that installed:

    package_chart.py version          prints the chart version: <N.N.N of Chart.yaml>-<channel>.<BUILD_NUMBER>,
                                      e.g. 0.1.0-develop.52 or 0.1.0-staging.7
    package_chart.py stage            copies the chart to built-chart/src/<chart>; leads-api gets the images of
                                      LEADS_IMAGES (the leads-images.args file the deploy used: leads-api and,
                                      when it was on, telephony, all pinned by digest) and the oan.org annotations;
                                      Jenkins then runs `helm package` on it (helm is a container there)
    package_chart.py develop-charts   staging: prints "<version> <source commit>" of each entry of the chart in
                                      repository/develop/ of oan-helm, newest first. Jenkins picks the one built
                                      from this source tree (oan.org/promoted-from).
    package_chart.py publish          adds the one archive in built-chart/ to repository/<channel>/ of oan-helm with
                                      oan-helm's scripts/ci/publish_chart.py (the publisher a2c, grievance, DA and
                                      sandbox use). The channel follows from the version.

Only the N.N.N part of Chart.yaml's version is used, and a published version is never replaced, so bump `version`
there for a new release line. Images are pinned by digest only: their tags stay as the build pushed them.

Environment: PUBLISH_CHART, CHART_CHANNEL (develop|staging), BUILD_NUMBER; stage also SOURCE_COMMIT, COMMIT_SUBJECT,
LEADS_IMAGES (leads-api only) and, on staging, PROMOTED_FROM; publish needs GH_TOKEN with push access to oan-helm. DRY_RUN=1 publishes nothing.
Standard library only; runs on the stock python3 (3.7+) of the Jenkins agents.

Exit codes: 0 done (or already published by an earlier run of this commit), 1 failure, 3 no credential.
"""

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# Each chart this repository publishes: its directory, Helm release, per-environment values file, and whether the
# packaged chart pins the deployed images (leads-images.args).
CHARTS = {
	"leads-api": {"dir": "helm/leads-api", "release": "leads-api", "values": "leads-api.yaml", "images": True},
	"oan-leads-gateway": {
		"dir": "apisix/k8s",
		"release": "leads-gateway",
		"values": "oan-leads-gateway.yaml",
		"images": False,
	},
}
SUBCHART = "telephony"
OUTPUT = ROOT / "built-chart"
CHANNELS = ("develop", "staging")
DEPLOY_ENV = {"develop": "dev", "staging": "staging"}
NAMESPACE = "leads"
SOURCE_SLUG = "Centre-for-Open-Societal-Systems/leads-api"
OAN_HELM_SLUG = "Centre-for-Open-Societal-Systems/oan-helm"
RAW = "https://raw.githubusercontent.com/%s/%s/%s"
ALREADY_PUBLISHED = 4
# Keys of leads-images.args that the packaged chart takes; anything else (telephony.enabled) keeps the chart default.
IMAGE_KEY = re.compile(r"(?:telephony\.(leadService|eventPublisher|freeswitch)\.)?image\.(repository|tag|digest)")


def chart(env):
	"""(name, settings) of the chart PUBLISH_CHART names (default leads-api)."""
	name = env.get("PUBLISH_CHART") or "leads-api"
	if name not in CHARTS:
		raise ValueError("PUBLISH_CHART must be one of %s, not %r" % (", ".join(sorted(CHARTS)), name))
	return name, CHARTS[name]


def channel(env):
	name = env.get("CHART_CHANNEL", "")
	if name not in CHANNELS:
		raise ValueError("CHART_CHANNEL must be develop or staging, not %r" % name)
	return name


def chart_version(env):
	"""<N.N.N>-<develop|staging>.<BUILD_NUMBER>: the form publish_chart.py sends to repository/<channel>/."""
	source = chart(env)[1]["dir"]
	text = (ROOT / source / "Chart.yaml").read_text(encoding="utf-8")
	match = re.search(r"(?m)^version:\s*['\"]?(\d+\.\d+\.\d+)", text)
	if not match:
		raise ValueError("no version N.N.N[-...] in %s/Chart.yaml" % source)
	if not env.get("BUILD_NUMBER", "").isdigit():
		raise ValueError("BUILD_NUMBER is not a number")
	return "%s-%s.%s" % (match.group(1), channel(env), env["BUILD_NUMBER"])


def image_settings(path):
	"""{(values file, block, field): value} from a leads-images.args file (one Helm argument per line)."""
	lines = [line.strip() for line in Path(path).read_text(encoding="utf-8").splitlines() if line.strip()]
	settings = {}
	for flag, assignment in zip(lines[::2], lines[1::2]):
		if flag not in ("--set", "--set-string"):
			raise ValueError("unexpected %s in %s" % (flag, path))
		key, _, value = assignment.partition("=")
		found = IMAGE_KEY.fullmatch(key)
		if found:
			block, field = found.groups()
			target = ("charts/%s/values.yaml" % SUBCHART, block) if block else ("values.yaml", "image")
			settings[target + (field,)] = value
	if ("values.yaml", "image", "digest") not in settings:
		raise ValueError("%s pins no leads-api image digest" % path)
	return settings


def set_field(text, block, field, value):
	"""values text with <block>.image.<field> (or image.<field> for block "image") set to value."""
	lines = text.split("\n")
	start = lines.index(block + ":")
	end = next((i for i in range(start + 1, len(lines)) if re.match(r"[^\s#]", lines[i])), len(lines))
	indent = "  " if block == "image" else "    "
	if block != "image":
		start = next(i for i in range(start, end) if lines[i] == "  image:")
	for i in range(start + 1, end):
		if lines[i].startswith(indent + field + ":"):
			lines[i] = "%s%s: %s" % (indent, field, json.dumps(value))
			return "\n".join(lines)
		if lines[i].strip() and not lines[i].startswith(indent) and not lines[i].lstrip().startswith("#"):
			break
	raise ValueError("%s has no image.%s" % (block, field))


def annotate(text, notes):
	"""Chart.yaml with `notes` set under annotations: (added when missing; an existing key is replaced)."""
	lines = text.rstrip("\n").split("\n")
	if "annotations:" not in lines:
		lines.append("annotations:")
	start = lines.index("annotations:")
	end = start + 1
	while end < len(lines) and lines[end].startswith("  "):
		end += 1
	kept = [line for line in lines[start + 1 : end] if line.strip().split(":", 1)[0] not in notes]
	added = ["  %s: %s" % (key, json.dumps(value)) for key, value in notes.items()]
	return "\n".join(lines[: start + 1] + kept + added + lines[end:]) + "\n"


def stage_build(env):
	name = channel(env)
	chart_name, spec = chart(env)
	settings = image_settings(env["LEADS_IMAGES"]) if spec["images"] else {}
	staged = OUTPUT / "src" / chart_name
	shutil.rmtree(str(OUTPUT), ignore_errors=True)
	shutil.copytree(str(ROOT / spec["dir"]), str(staged))
	for values in sorted({key[0] for key in settings}):
		target = staged / values
		text = target.read_text(encoding="utf-8")
		for (file_name, block, field), value in sorted(settings.items()):
			if file_name == values:
				text = set_field(text, block, field, value)
		target.write_text(text, encoding="utf-8")
	notes = {
		"oan.org/source-repository": SOURCE_SLUG,
		"oan.org/source-commit": env["SOURCE_COMMIT"],
		"oan.org/source-subject": env.get("COMMIT_SUBJECT", "")[:200],
		"oan.org/release-name": spec["release"],
		"oan.org/release-namespace": NAMESPACE,
		"oan.org/values-overlay": "helm/environments/%s/%s" % (DEPLOY_ENV[name], spec["values"]),
		"oan.org/chart-source": "https://github.com/%s/tree/%s/%s" % (SOURCE_SLUG, name, spec["dir"]),
	}
	if name == "staging":
		if not env.get("PROMOTED_FROM"):
			raise ValueError("staging needs PROMOTED_FROM, the develop chart of this source tree")
		notes["oan.org/promoted-from"] = env["PROMOTED_FROM"]
	metadata = staged / "Chart.yaml"
	metadata.write_text(annotate(metadata.read_text(encoding="utf-8"), notes), encoding="utf-8")
	print("staged %s %s%s" % (chart_name, chart_version(env), " with:" if settings else ""))
	for (file_name, block, field), value in sorted(settings.items()):
		print("  %s %s.image.%s = %s" % (file_name, block, field, value))
	return 0


def main_commit(env):
	"""The newest commit of oan-helm main: a branch URL on raw.githubusercontent.com is cached for minutes."""
	headers = {"Accept": "application/vnd.github.sha"}
	if env.get("GH_TOKEN"):
		headers["Authorization"] = "Bearer " + env["GH_TOKEN"]
	request = urllib.request.Request("https://api.github.com/repos/%s/commits/main" % OAN_HELM_SLUG, headers=headers)
	return urllib.request.urlopen(request, timeout=60).read().decode("ascii").strip()


def develop_charts(env):
	"""(version, source commit) of every entry of the PUBLISH_CHART chart in repository/develop/index.yaml, newest first."""
	name = chart(env)[0]
	index = urllib.request.urlopen(
		RAW % (OAN_HELM_SLUG, main_commit(env), "repository/develop/index.yaml"), timeout=60
	).read().decode("utf-8")
	entries, entry, inside = [], None, False
	for line in index.splitlines():
		if re.match(r"  [^\s-].*:$", line):
			inside = line.strip() == name + ":"
			continue
		if not inside:
			continue
		if line.startswith("  - "):
			entry = {}
			entries.append(entry)
		found = re.match(r"(?:      (oan\.org/source-commit)|    (version)): ['\"]?([^'\"\s]+)", line)
		if found and entry is not None:
			entry["commit" if found.group(1) else "version"] = found.group(3)
	entries = [item for item in entries if {"version", "commit"} <= set(item)]
	return sorted(entries, key=lambda item: int(item["version"].rsplit(".", 1)[-1]), reverse=True)


def develop_charts_build(env):
	for entry in develop_charts(env):
		print(entry["version"], entry["commit"])
	return 0


def publish_build(env):
	if env.get("DRY_RUN") != "1" and not env.get("GH_TOKEN"):
		print("FAIL: no GitHub credential: the chart was not published.")
		return 3
	archives = sorted(OUTPUT.glob("*.tgz"))
	if len(archives) != 1:
		raise ValueError("expected the one archive of this build in %s" % OUTPUT.relative_to(ROOT))
	work = Path(tempfile.mkdtemp(prefix="leads-chart-"))
	try:
		publisher = work / "publish_chart.py"
		publisher.write_bytes(
			urllib.request.urlopen(
				RAW % (OAN_HELM_SLUG, main_commit(env), "scripts/ci/publish_chart.py"), timeout=60
			).read()
		)
		result = subprocess.run([sys.executable, str(publisher), str(archives[0])], env=env)
	finally:
		shutil.rmtree(str(work), ignore_errors=True)
	if result.returncode == ALREADY_PUBLISHED:
		# publish_chart.py returns 4 only when the published archive has this archive's source commit.
		print("%s was published by an earlier run of this commit." % archives[0].name)
		return 0
	return result.returncode


def main(argv=None, env=None):
	argv = sys.argv[1:] if argv is None else argv
	env = dict(os.environ if env is None else env)
	actions = {
		"version": lambda e: print(chart_version(e)) or 0,
		"stage": stage_build,
		"develop-charts": develop_charts_build,
		"publish": publish_build,
	}
	if len(argv) != 1 or argv[0] not in actions:
		print("usage: package_chart.py version|stage|develop-charts|publish")
		return 1
	try:
		return actions[argv[0]](env)
	except (KeyError, ValueError, StopIteration, OSError, subprocess.CalledProcessError) as error:
		print("FAIL: %s: %s" % (error.__class__.__name__, error))
		return 1


if __name__ == "__main__":
	sys.exit(main())
