// Builds the song data that ships with the app from OTOGE DB (github.com/zvuc/otoge-db), which collects SEGA's
// public maimai song data for the Japanese and the international version:
//   android/app/src/main/assets/song_titles.txt  every title, one per line (what SongSpotter compares reads with)
//   android/app/src/main/assets/song_cards.tsv   title, jacket file, levels (what the card on the stream shows)
// Run `node tools/build-song-data.mjs` when many songs have been added, and commit the two files.
// Jackets themselves are not stored: the app fetches them by file name through the server when a song is recognized.
import { readFileSync, writeFileSync } from "node:fs";

const BASE = "https://raw.githubusercontent.com/zvuc/otoge-db/master/maimai/data/";
const ASSETS = new URL("../android/app/src/main/assets/", import.meta.url);
const LEVELS = ["bas", "adv", "exp", "mas", "remas"];

/** `node tools/build-song-data.mjs <folder>` reads music-ex.json and music-ex-intl.json from a folder instead */
const local = process.argv[2];
const load = async (name) =>
  local ? JSON.parse(readFileSync(`${local}/${name}`, "utf8")) : await (await fetch(BASE + name)).json();
const clean = (s) => String(s ?? "").replace(/[\t\r\n]+/g, " ").trim();

const jp = await load("music-ex.json");
const intl = await load("music-ex-intl.json");

// titles: both versions, in the order they come, each once
const titles = [...new Set([...jp, ...intl].map((s) => clean(s.title)).filter(Boolean))];
writeFileSync(new URL("song_titles.txt", ASSETS), titles.join("\n") + "\n");

// cards: the international entry first (its levels are the ones on the cabinets here), the Japanese one for songs
// that only exist there. A title that two different songs share ("Link") gets no card data: it cannot be told apart.
const byTitle = new Map();
for (const s of [...intl, ...jp]) {
  const title = clean(s.title);
  if (!title) continue;
  const image = clean(s.image_url).replace(/\.png$/, "");
  const row = {
    image: /^[0-9a-f]{8,32}$/.test(image) ? image : "",
    st: LEVELS.map((l) => clean(s[`lev_${l}`])),
    dx: LEVELS.map((l) => clean(s[`dx_lev_${l}`])),
  };
  const seen = byTitle.get(title);
  if (!seen) byTitle.set(title, row);
  else if (seen.image && row.image && seen.image !== row.image) seen.ambiguous = true;
}
const lines = [];
for (const [title, r] of byTitle) {
  if (r.ambiguous) continue;
  const levels = (l) => (l.some(Boolean) ? l.join(",") : "");
  if (!r.image && !levels(r.st) && !levels(r.dx)) continue;
  lines.push([title, r.image, levels(r.st), levels(r.dx)].join("\t"));
}
writeFileSync(new URL("song_cards.tsv", ASSETS), lines.join("\n") + "\n");
console.log(`${titles.length} titles, ${lines.length} cards`);
