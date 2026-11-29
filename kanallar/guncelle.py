#!/usr/bin/env python3
"""Turk TV ve radyo kanal listelerini olusturur.

Ciktilar (bu klasore yazilir):
  tv.m3u    - iptv-org Turkiye listesi + Free-TV Turkiye listesi, ucretli
              (abonelikli) kanallar cikarilmis halde
  radyo.m3u - Radio Browser'daki calisan Turkiye radyolari, sehre gore gruplu

Uygulama bu dosyalari GitHub'dan (master dali) indirir. Liste her gun
.github/workflows/kanallar.yml tarafindan yeniden olusturulur.
"""

import json
import os
import re
import sys
import urllib.request

OUT_DIR = os.path.dirname(os.path.abspath(__file__))
UA = "Fermata-TR-kanal-listesi/1.0 (+https://github.com/Tevatir/fermata)"

TV_SOURCES = [
    "https://iptv-org.github.io/iptv/countries/tr.m3u",
    "https://raw.githubusercontent.com/Free-TV/IPTV/master/playlists/playlist_turkey.m3u8",
]

# Normalde sadece ucretli abonelikle izlenebilen kanallar. Bunlar listeye alinmaz.
PAID_CHANNELS = re.compile(
    r"bein|bbc (earth|first)|baby ?tv|cartoon network|disney|eurosport|"
    r"\bfx\b|moviesmart|national geographic|nat ?geo|\bs sport|viasat|"
    r"discovery|tlc|tod\b|exxen|blutv|digiturk|tivibu|d-?smart|smart spor|"
    r"persiana|history channel|da vinci|nickelodeon|e2\b",
    re.IGNORECASE,
)

RADIO_SERVERS = [
    "https://all.api.radio-browser.info",
    "https://de1.api.radio-browser.info",
    "https://nl1.api.radio-browser.info",
    "https://at1.api.radio-browser.info",
]


def fetch(url, timeout=60):
    req = urllib.request.Request(url, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read().decode("utf-8", errors="replace")


def parse_m3u(text):
    """M3U metnini (extinf_satiri, ek_satirlar, url) listesine cevirir."""
    entries = []
    extinf, extra = None, []
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        if line.startswith("#EXTINF"):
            extinf, extra = line, []
        elif line.startswith("#EXTM3U"):
            continue
        elif line.startswith("#"):
            if extinf is not None:
                extra.append(line)
        elif extinf is not None:
            entries.append((extinf, extra, line))
            extinf, extra = None, []
    return entries


def channel_name(extinf):
    name = extinf.rsplit(",", 1)[-1]
    # "(1080p)", "[Not 24/7]", "Ⓖ" gibi ekleri at
    name = re.sub(r"\(\d+p\)|\[[^\]]*\]|[Ⓐ-ⓩ]", "", name)
    return re.sub(r"\s+", " ", name).strip()


def norm(name):
    return re.sub(r"[^a-z0-9]", "", name.lower().replace("türk", "turk"))


def build_tv():
    seen_urls, seen_names, out = set(), set(), []
    removed = []
    for src in TV_SOURCES:
        try:
            entries = parse_m3u(fetch(src))
        except Exception as e:  # noqa: BLE001
            print(f"UYARI: {src} indirilemedi: {e}", file=sys.stderr)
            continue
        for extinf, extra, url in entries:
            name = channel_name(extinf)
            if PAID_CHANNELS.search(name):
                removed.append(name)
                continue
            key = norm(name)
            if url in seen_urls or key in seen_names:
                continue
            seen_urls.add(url)
            seen_names.add(key)
            out.append((extinf, extra, url))
    if not out:
        raise RuntimeError("Hic TV kanali alinamadi")
    print(f"TV: {len(out)} kanal, {len(removed)} ucretli kanal cikarildi: "
          f"{', '.join(sorted(set(removed)))}")
    lines = ["#EXTM3U"]
    for extinf, extra, url in out:
        lines.append(extinf)
        lines.extend(extra)
        lines.append(url)
    return "\n".join(lines) + "\n"


def m3u_attr(value):
    return (value or "").replace('"', "'").replace("\n", " ").strip()


# Radyo turleri: (grup adi, etiketlerde/isimde aranacak kelimeler). Ilk eslesen kullanilir.
RADIO_GENRES = [
    ("Haber", ("news", "haber", "talk", "gündem")),
    ("Spor", ("sport", "spor")),
    ("Dini", ("relig", "islam", "dini", "kuran", "quran", "ilahi", "tasavvuf")),
    ("Çocuk", ("child", "kids", "çocuk", "cocuk")),
    ("Türk Halk Müziği", ("halk", "folk", "türkü", "turku", "thm", "bozlak")),
    ("Türk Sanat Müziği", ("sanat", "tsm", "classical turkish", "fasıl", "fasil")),
    ("Arabesk / Damar", ("arabesk", "damar", "fantezi")),
    ("Rock / Metal", ("rock", "metal")),
    ("Caz / Blues", ("jazz", "caz", "blues", "soul")),
    ("Klasik", ("classical", "klasik", "opera")),
    ("Rap / Hip-Hop", ("rap", "hip hop", "hiphop", "hip-hop")),
    ("Elektronik / Dans", ("dance", "electro", "house", "techno", "trance", "edm", "club")),
    ("Slow / Aşk", ("slow", "love", "romantic", "aşk")),
    ("Nostalji", ("80s", "90s", "70s", "oldies", "nostalji", "retro")),
    ("Pop", ("pop", "hits", "top 40", "top40")),
]
POPULAR_COUNT = 50


def radio_group(station):
    text = " ".join([(station.get("tags") or ""), (station.get("name") or "")]).lower()
    for group, words in RADIO_GENRES:
        if any(w in text for w in words):
            return group
    return "Diğer"


def build_radio():
    query = ("/json/stations/bycountrycodeexact/TR"
             "?hidebroken=true&order=clickcount&reverse=true&limit=5000")
    stations, last_err = None, None
    for server in RADIO_SERVERS:
        try:
            stations = json.loads(fetch(server + query))
            break
        except Exception as e:  # noqa: BLE001
            last_err = e
            print(f"UYARI: {server} yanit vermedi: {e}", file=sys.stderr)
    if stations is None:
        raise RuntimeError(f"Radio Browser'a ulasilamadi: {last_err}")

    # Istasyonlar dinlenme sayisina gore sirali gelir.
    seen, picked = set(), []
    for s in stations:
        url = (s.get("url_resolved") or s.get("url") or "").strip()
        name = m3u_attr(s.get("name"))
        if not url or not name or url in seen:
            continue
        seen.add(url)
        picked.append((name, url, m3u_attr(s.get("favicon")), radio_group(s)))
    if not picked:
        raise RuntimeError("Hic radyo istasyonu alinamadi")

    def entry(name, url, logo, group):
        attrs = f'tvg-name="{name}" group-title="{group}"'
        if logo:
            attrs += f' tvg-logo="{logo}"'
        return [f"#EXTINF:-1 {attrs},{name}", url]

    lines = ["#EXTM3U"]
    # En cok dinlenenler en ustte ayri bir grup olarak da yer alir.
    for name, url, logo, _ in picked[:POPULAR_COUNT]:
        lines += entry(name, url, logo, "En Çok Dinlenenler")
    groups = {}
    for name, url, logo, group in picked:
        groups.setdefault(group, []).append(entry(name, url, logo, group))
    order = [g for g, _ in RADIO_GENRES] + ["Diğer"]
    for group in order:
        for e in groups.get(group, []):
            lines += e
    print(f"Radyo: {len(picked)} istasyon; " +
          ", ".join(f"{g}: {len(groups[g])}" for g in order if g in groups))
    return "\n".join(lines) + "\n"


def write(name, content):
    path = os.path.join(OUT_DIR, name)
    with open(path, "w", encoding="utf-8") as f:
        f.write(content)


def main():
    failed = False
    for name, builder in (("tv.m3u", build_tv), ("radyo.m3u", build_radio)):
        try:
            write(name, builder())
        except Exception as e:  # noqa: BLE001
            # Eski liste yerinde kalir; sadece hata bildirilir.
            print(f"HATA: {name} olusturulamadi: {e}", file=sys.stderr)
            failed = True
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
