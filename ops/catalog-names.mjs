// Build a self-contained dictionary with no card text, images or runtime dependency on Frontend.
// Run from Backend with node ops/catalog-names.mjs ../Frontend when refreshing the dictionaries.
import { readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
const output = resolve("src/main/resources/catalog-names.tsv");
process.chdir(resolve(process.argv[2] ?? "../Frontend"));
const read = path => JSON.parse(readFileSync(path, "utf8"));
const { pokemonKo, pokemonName } = await import(pathToFileURL(resolve("scripts/translate.mjs")));
const normalize = text => (text ?? "").toLowerCase().replace(/[^a-z0-9]/g, "");
const names = new Map();
function add(group, key, name) {
  if (!key || !name || /[\r\n\t]/.test(key + name)) return;
  const id = group + "\t" + key.toLowerCase();
  names.set(id, names.has(id) && names.get(id) !== name ? null : name);
}
for (const [id, item] of Object.entries(read("scripts/optcg-ko.json"))) {
  add("OP", id.replace(/-p\d+$/i, ""), item.name);
}
for (const [id, value] of Object.entries(read("scripts/ptcg-ko.json"))) {
  add("JA", id, value.name);
}
for (const [id, meta] of Object.entries(read("scripts/ptcg-en-meta.json"))) {
  const ko = pokemonKo(id);
  // A species name alone or a single guessed trainer match is insufficient.
  if (ko && meta.illustrator && normalize(ko.illustrator) === normalize(meta.illustrator) && pokemonName(meta.name) === ko.name) {
    add("EN", id + "|" + meta.name, ko.name);
  }
}
// Verified printed names indexed by both the credited illustrator and the full localized card name.
const credits = new Set(Object.values(read("scripts/ptcg-ko.json")).filter(c => normalize(c.illustrator))
    .map(c => normalize(c.illustrator) + "|" + c.name));
for (const entry of Object.values(read("scripts/pokemon-ko.json"))) {
  if(entry.ja && entry.ko) add("SPECIES_JA",entry.ja,entry.ko);
}
for (const [name, {ko}] of Object.entries(read("scripts/pokemon-ko.json"))) {
  for (const suffix of ["", " ex", " V", " VMAX", " VSTAR", " GX"]) {
    const translated = pokemonName(name + suffix);
    if (translated && translated.includes(ko)) add("CARD",name + suffix,translated);
  }
}
for (const credit of credits) add("CREDIT",credit,"1");
const ranges = read("lib/live-rarities.json");
for (const [set,groups] of Object.entries(ranges.sets)) {
  for (const [index,keys] of Object.entries(groups)) for (const token of keys.split(" ")) {
    const [first,last] = token.split("~");
    if (!last) add("RARITY",set+"-"+first,ranges.names[index]);
    else for (let n=Number(first); n<=Number(last); n++) add("RARITY",set+"-"+String(n).padStart(first.length,"0"),ranges.names[index]);
  }
}
for (const [game, words] of Object.entries(read("lib/search-names.json"))) {
  for (const [key, english] of Object.entries(words)) if (key !== "낙원드래고나" || english !== "stellar crown") add(game, key, english);
}
const lines = [...names].filter(([, name]) => name).map(([id,name]) => id + "\t" + name).sort();
writeFileSync(output, lines.join("\n") + "\n");
console.log(lines.length + " verified names and search aliases");
