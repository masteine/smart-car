const repository = "https://github.com/masteine/smart-car";
const releasesApi = "https://api.github.com/repos/masteine/smart-car/releases?per_page=100";
const dateFormat = new Intl.DateTimeFormat("uk-UA", { dateStyle: "long", timeZone: "Europe/Kyiv" });
const sizeFormat = new Intl.NumberFormat("uk-UA", { maximumFractionDigits: 1 });

const download = document.querySelector("#download-apk");
const downloadLabel = document.querySelector("#download-label");
const downloadInfo = document.querySelector("#download-info");
const releaseStatus = document.querySelector("#release-status");
const releaseList = document.querySelector("#release-list");
const retry = document.querySelector("#retry");

async function publishedReleases() {
  const releases = [];
  let url = releasesApi;
  while (url) {
    const response = await fetch(url, { headers: { Accept: "application/vnd.github+json" } });
    if (!response.ok) throw new Error(`GitHub Releases: ${response.status}`);

    const page = await response.json();
    releases.push(...page.filter((release) => !release.draft && release.published_at));
    url = response.headers.get("link")?.match(/<(https:\/\/api\.github\.com\/[^>]+)>;\s*rel="next"/)?.[1];
  }
  return releases.sort((left, right) => Date.parse(right.published_at) - Date.parse(left.published_at));
}

function releaseApk(release) {
  const fileName = `playauto-${release.tag_name}.apk`;
  const source = `${repository}/releases/download/${encodeURIComponent(release.tag_name)}/${encodeURIComponent(fileName)}`;
  return release.assets.find((asset) =>
    asset.state === "uploaded" && asset.name === fileName && asset.browser_download_url === source,
  );
}

function textElement(tag, text, className) {
  const node = document.createElement(tag);
  node.textContent = text;
  if (className) node.className = className;
  return node;
}

function releaseNotes(markdown) {
  const notes = document.createDocumentFragment();
  let list;
  for (const line of markdown.trim().split(/\r?\n/)) {
    const bullet = /^\s*[-*+]\s+(.+)$/.exec(line);
    if (bullet) {
      if (!list) {
        list = document.createElement("ul");
        notes.append(list);
      }
      list.append(textElement("li", bullet[1]));
      continue;
    }

    list = undefined;
    const heading = /^#{1,6}\s+(.+)$/.exec(line);
    if (line.trim()) notes.append(textElement(heading ? "h3" : "p", heading?.[1] ?? line));
  }
  return notes;
}

function releaseEntry(release, apk, open) {
  const entry = textElement("details", "", "release");
  entry.open = open;
  const summary = document.createElement("summary");
  const date = textElement("time", dateFormat.format(new Date(release.published_at)), "release-date");
  date.dateTime = release.published_at;
  summary.append(textElement("span", release.tag_name, "release-version"), date);
  if (release.prerelease) summary.append(textElement("span", "Тестовий реліз", "release-date"));

  const body = textElement("div", "", "release-body");
  body.append(releaseNotes(release.body?.trim() || "Опис змін відсутній."));

  const links = textElement("div", "", "release-links");
  if (apk) {
    const file = textElement("a", "Завантажити APK");
    file.href = apk.browser_download_url;
    links.append(file);
  }
  const github = textElement("a", "Реліз на GitHub");
  github.href = `${repository}/releases/tag/${encodeURIComponent(release.tag_name)}`;
  links.append(github);
  body.append(links);
  entry.append(summary, body);
  return entry;
}

async function loadReleases() {
  retry.hidden = true;
  releaseStatus.textContent = "Завантажуємо релізи…";
  try {
    const releases = (await publishedReleases()).map((release) => ({ release, apk: releaseApk(release) }));
    const latest = releases.find(({ release, apk }) => !release.prerelease && apk);

    releaseList.replaceChildren(...releases.map(({ release, apk }, index) => releaseEntry(release, apk, index === 0)));
    releaseStatus.textContent = releases.length ? "" : "Опублікованих релізів поки немає.";
    if (latest) {
      const { release, apk } = latest;
      download.href = apk.browser_download_url;
      downloadLabel.textContent = "Завантажити APK";
      downloadInfo.textContent = `${release.tag_name} · ${sizeFormat.format(apk.size / 1048576)} МБ · Android 10+`;
    } else {
      downloadInfo.textContent = "Стабільний APK ще не опубліковано.";
    }
  } catch {
    releaseStatus.textContent = "Не вдалося завантажити історію змін. Релізи можна переглянути на GitHub.";
    retry.hidden = false;
  }
}

retry.addEventListener("click", loadReleases);
loadReleases();
