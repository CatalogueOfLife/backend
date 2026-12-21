#!/usr/bin/env python3
"""
Impact report comparing GBIF's species matching (matching-ws, as stored in the interpreted occurrences)
with the CLB usage matcher behind the GBIF compatible /match/gbif of a WsMatchingServer.
Modelled on GBIF's pre-backbone-release impact reports (gbif/pipelines gbif/ingestion/pre-backbone-release).

Name matching only: no taxonID, scientificNameID or taxonConceptID is ever sent to either service.

  match   <download.zip|tsv> --out proposed.tsv   match every verbatim row >= --min-occurrences against CLB,
                                                  with --gbif also against a GBIF matching-ws, live and without ids
  report  proposed.tsv --out DIR [--verify v.tsv]  categorise, write DIR/diff.tsv and DIR/report.html
  verify  DIR/diff.tsv --out verify.tsv            re-ask live api.gbif.org for the top differing rows

  sample  proposed.tsv --out q.txt --weight rows|occurrences   query strings for bench, drawn from a match result
  bench   q.txt --target clb|gbif --base URL --out bench.tsv  load one service alone at fixed concurrency levels

match times every call on its own (clb_ms, gbif_ms): both services are asked one after the other per row, by
--threads rows at once, so the times are those of each service under that load, not of either service alone.

The download is a GBIF SQL_TSV_ZIP, see docs/GBIF-MATCH.md. Python 3.9+, standard library only.
"""
import argparse
import array
import concurrent.futures
import csv
import heapq
import html
import io
import json
import math
import multiprocessing
import os
import random
import subprocess
import sys
import threading
import time
import urllib.parse
import zipfile
from collections import Counter, defaultdict
from http.client import HTTPConnection, HTTPSConnection

csv.field_size_limit(sys.maxsize)

COL_CHECKLIST = "7ddf754f-d193-4cc9-b351-99906754a03b"
GBIF_API = "https://api.gbif.org"
RANKS = ["kingdom", "phylum", "class", "order", "family", "genus", "species"]

# verbatim download column -> GBIF v2 match parameter. Ids are deliberately absent.
PARAMS = [
  ("v_scientificname", "scientificName"),
  ("v_scientificnameauthorship", "scientificNameAuthorship"),
  ("v_taxonrank", "taxonRank"),
  ("v_verbatimtaxonrank", "verbatimTaxonRank"),
  ("v_genericname", "genericName"),
  ("v_specificepithet", "specificEpithet"),
  ("v_infraspecificepithet", "infraspecificEpithet"),
  ("v_kingdom", "kingdom"),
  ("v_phylum", "phylum"),
  ("v_class", "class"),
  ("v_order", "order"),
  ("v_superfamily", "superfamily"),
  ("v_family", "family"),
  ("v_subfamily", "subfamily"),
  ("v_tribe", "tribe"),
  ("v_subtribe", "subtribe"),
  ("v_genus", "genus"),
  ("v_subgenus", "subgenus"),
]
VERBATIM = [c for c, _ in PARAMS] + ["v_nomenclaturalcode"]
IDS = ["v_taxonid", "v_scientificnameid", "v_taxonconceptid"]
CURRENT = ["taxonkey", "acceptedtaxonkey"] + [r + "key" for r in RANKS] + \
          ["scientificname", "acceptedscientificname", "taxonrank", "taxonomicstatus", "issues"]
MATCH_FIELDS = ["matchType", "confidence", "note", "usageKey", "usageName", "usageRank", "usageStatus",
                "acceptedKey", "acceptedName"] + [r + "Key" for r in RANKS] + [r + "Name" for r in RANKS]
PROPOSED = ["clb_" + f for f in MATCH_FIELDS] + ["clb_error"]
LIVE = ["gbif_" + f for f in MATCH_FIELDS] + ["gbif_error"]
TIMES = ["clb_ms", "gbif_ms"]  # the duration of each call, last attempt only
OUT_COLS = ["row", "occurrences", "id_flag"] + VERBATIM + IDS + ["cur_" + c for c in CURRENT] + PROPOSED + LIVE + TIMES

# categories, most severe first
CATEGORIES = [
  ("DIFF_KINGDOM", "different kingdom"),
  ("DIFF_PHYLUM", "same kingdom, different phylum"),
  ("DIFF_CLASS", "same phylum, different class"),
  ("DIFF_ORDER", "same class, different order"),
  ("DIFF_FAMILY", "same order, different family"),
  ("DIFF_GENUS", "same family, different genus"),
  ("DIFF_SPECIES", "same genus, different species"),
  ("DIFF_OTHER", "different usage, all shared ranks agree"),
  ("CLB_NONE", "GBIF matched exactly or to a higher rank, CLB found nothing"),
  ("CLB_NONE_FUZZY", "GBIF matched fuzzily, CLB found nothing - the known gap"),
  ("CLB_COARSER", "CLB matched an ancestor of GBIF's match"),
  ("CLB_FINER", "CLB matched a descendant of GBIF's match"),
  ("GBIF_NONE", "CLB matched, GBIF found nothing"),
  ("CLB_ERROR", "the CLB request failed, e.g. no name at all"),
  ("SAME_ACCEPTED", "another usage of the same accepted taxon"),
  ("SAME", "same usage"),
  ("SAME_NONE", "neither matched"),
]
AGREE = {"SAME", "SAME_NONE"}


def log(msg):
  print(time.strftime("%H:%M:%S"), msg, file=sys.stderr, flush=True)


def clean(v):
  if v is None or v == "\\N":
    return ""
  return v.replace("\t", " ").replace("\n", " ").replace("\r", " ").strip()


def open_text(path):
  """The first .csv/.tsv/.txt member of a zip, or a plain file."""
  if path.endswith(".zip"):
    z = zipfile.ZipFile(path)
    member = next(n for n in z.namelist() if not n.endswith("/") and not n.startswith("__"))
    log(f"reading {member} from {path}")
    return io.TextIOWrapper(z.open(member), encoding="utf-8", newline="")
  return open(path, encoding="utf-8", newline="")


def read_tsv(path, lower=False):
  """Rows as dicts. GBIF downloads need lower=True, their header case is not guaranteed."""
  with open_text(path) as f:
    reader = csv.reader(f, delimiter="\t", quoting=csv.QUOTE_NONE)
    header = [h.strip().lower() if lower else h.strip() for h in next(reader)]
    for row in reader:
      yield {h: clean(row[i]) if i < len(row) else "" for i, h in enumerate(header)}


def match_params(rec):
  return [(p, rec[c]) for c, p in PARAMS if rec.get(c)]


def url(base, params, gbif=False):
  q = list(params)
  if gbif:
    q.append(("checklistKey", COL_CHECKLIST))
  q.append(("verbose", "true"))
  return base.rstrip("/") + ("/v2/species/match?" if gbif else "/match/gbif?") + urllib.parse.urlencode(q)


class Client:
  """One keep-alive connection per thread."""

  def __init__(self, base):
    self.parsed = urllib.parse.urlparse(base)
    self.local = threading.local()

  def conn(self, fresh=False):
    c = getattr(self.local, "conn", None)
    if c is None or fresh:
      cls = HTTPSConnection if self.parsed.scheme == "https" else HTTPConnection
      c = cls(self.parsed.hostname or "localhost", self.parsed.port, timeout=60)
      self.local.conn = c
    return c

  def get(self, path):
    """(json, error) of a GET, see timed_get."""
    resp, err, _ = self.timed_get(path)
    return resp, err

  def timed_get(self, path):
    """(json, error, ms): ms is the duration of the last attempt, from sending the request to reading the whole body."""
    err, ms = "retries exhausted", None
    for attempt in range(3):
      t0 = time.perf_counter()
      try:
        c = self.conn(fresh=attempt > 0)
        c.request("GET", path, headers={"Accept": "application/json", "User-Agent": "clb-gbif-impact"})
        r = c.getresponse()
        body = r.read()
      except Exception as e:  # connection reset, timeout
        err, ms = f"{type(e).__name__}: {e}", None
        time.sleep(1 + attempt)
        continue
      ms = (time.perf_counter() - t0) * 1000
      if r.status == 200:
        return json.loads(body), None, ms
      err = f"HTTP {r.status}: {body[:200].decode('utf-8', 'replace')}"
      if r.status not in (429, 502, 503, 504):
        break
      time.sleep(2 ** attempt)
    return None, clean(err), ms


def parse_match(resp):
  """GBIF v2 match response -> MATCH_FIELDS dict. Works for both services."""
  d = {f: "" for f in MATCH_FIELDS}
  if not resp:
    return d
  diag = resp.get("diagnostics") or {}
  d["matchType"] = diag.get("matchType") or ""
  d["confidence"] = str(diag.get("confidence") or "")
  d["note"] = clean(diag.get("note") or "")
  u = resp.get("usage")
  if u:
    d["usageKey"] = str(u.get("key") or "")
    d["usageName"] = clean(u.get("name") or "")
    d["usageRank"] = u.get("rank") or ""
    d["usageStatus"] = u.get("status") or ""
    acc = resp.get("acceptedUsage") or u
    d["acceptedKey"] = str(acc.get("key") or "")
    d["acceptedName"] = clean(acc.get("name") or "")
    for rn in resp.get("classification") or []:
      r = (rn.get("rank") or "").lower()
      if r in RANKS:
        d[r + "Key"] = str(rn.get("key") or "")
        d[r + "Name"] = clean(rn.get("name") or "")
  return d


def fmt_ms(ms):
  return "" if ms is None else f"{ms:.2f}"


def percentile(sorted_values, p):
  """Nearest rank percentile of an ascending list, None if empty."""
  if not sorted_values:
    return None
  return sorted_values[min(len(sorted_values) - 1, max(0, math.ceil(p / 100.0 * len(sorted_values)) - 1))]


def meta_path(proposed):
  """The metadata of the matched services is kept next to the match result, proposed.tsv -> proposed.meta.json."""
  return os.path.splitext(proposed)[0] + ".meta.json"


def fetch_meta(base, gbif):
  """The /metadata of a CLB matching server or a GBIF matching-ws, with the release they index."""
  path = urllib.parse.urlparse(base).path.rstrip("/") + ("/v2/species/match/metadata" if gbif else "/match/gbif/metadata")
  resp, err = Client(base).get(path)
  return {"base": base, "metadata": resp, "error": err}


def release_of(service):
  """(clbDatasetKey, alias, title, usages) of the release a service indexes, None if unknown."""
  idx = ((service or {}).get("metadata") or {}).get("mainIndex") or {}
  if not idx.get("clbDatasetKey"):
    return None
  return idx.get("clbDatasetKey"), idx.get("datasetAlias"), idx.get("datasetTitle"), idx.get("nameUsageCount")


def id_flag(rec):
  """1 if GBIF may have matched this row by one of its ids rather than by name."""
  if not any(rec.get(c) for c in IDS):
    return "0"
  issues = rec.get("issues", "")
  ignored = any(f in issues for f in ("_ID_IGNORED", "_ID_NOT_FOUND", "TAXON_MATCH_NAME_AND_ID_AMBIGUOUS"))
  return "0" if ignored else "1"


# ---------------------------------------------------------------- match
def cmd_match(a):
  done = 0
  if os.path.exists(a.out) and os.path.getsize(a.out) > 0:
    with open(a.out, encoding="utf-8") as f:
      if f.readline().rstrip("\n").split("\t") != OUT_COLS:
        sys.exit(f"{a.out} was written with other columns, by an older version of this script: start a new file")
      last = None
      for line in f:
        last = line
      if last and not last.startswith("row\t"):
        done = int(last.split("\t", 1)[0])
    log(f"resuming after row {done}")
  if done == 0 or not os.path.exists(meta_path(a.out)):
    meta = {"clb": fetch_meta(a.base, False), "gbif": fetch_meta(a.gbif, True) if a.gbif else None,
            "started": time.strftime("%Y-%m-%d %H:%M")}
    with open(meta_path(a.out), "w", encoding="utf-8") as f:
      json.dump(meta, f, indent=2)
    clb_rel, gbif_rel = release_of(meta["clb"]), release_of(meta["gbif"])
    log(f"CLB release {clb_rel}" + (f", GBIF release {gbif_rel}" if a.gbif else ""))
    if a.gbif and clb_rel and gbif_rel and clb_rel[0] != gbif_rel[0]:
      log(f"WARNING: CLB matches against dataset {clb_rel[0]}, GBIF against {gbif_rel[0]}")
  client = Client(a.base)
  base_path = urllib.parse.urlparse(a.base).path.rstrip("/")
  gbif = Client(a.gbif) if a.gbif else None
  gbif_path = urllib.parse.urlparse(a.gbif).path.rstrip("/") if a.gbif else ""

  def work(item):
    rownum, rec = item
    params = match_params(rec)
    if a.checklist_key:
      params.append(("checklistKey", a.checklist_key))
    query = urllib.parse.urlencode(params)
    resp, err, ms = client.timed_get(base_path + "/match/gbif?" + query) if params else (None, "no name", None)
    m = parse_match(resp)
    gm, gerr, gms = {f: "" for f in MATCH_FIELDS}, "", None
    if gbif:
      gresp, gerr, gms = gbif.timed_get(gbif_path + "/v2/species/match?" + query) if params else (None, "no name", None)
      gm = parse_match(gresp)
    out = [str(rownum), rec.get("occurrences", ""), id_flag(rec)]
    out += [rec.get(c, "") for c in VERBATIM + IDS]
    out += [rec.get(c, "") for c in CURRENT]
    out += [m[f] for f in MATCH_FIELDS] + [clean(err or "")]
    out += [gm[f] for f in MATCH_FIELDS] + [clean(gerr or "")]
    out += [fmt_ms(ms), fmt_ms(gms)]
    return "\t".join(out)

  def todo():
    for i, rec in enumerate(read_tsv(a.input, lower=True), start=1):
      if i <= done:
        continue
      if a.limit and i > a.limit:
        return
      try:
        occ = int(rec.get("occurrences") or 0)
      except ValueError:
        occ = 0
      if occ >= a.min_occurrences:
        yield i, rec

  new = done == 0
  start, n = time.time(), 0
  with open(a.out, "a", encoding="utf-8") as out, concurrent.futures.ThreadPoolExecutor(a.threads) as ex:
    if new:
      out.write("\t".join(OUT_COLS) + "\n")
    batch = []
    for item in todo():
      batch.append(item)
      if len(batch) >= a.threads * 50:
        lines = list(ex.map(work, batch))  # keeps the input order, so a resume can trust the last row
        for line in lines:
          out.write(line + "\n")
        n += len(batch)
        batch = []
        out.flush()
        log(f"{n} rows matched, {n / (time.time() - start):.0f}/s" + batch_latency(lines))
    for line in ex.map(work, batch):
      out.write(line + "\n")
    n += len(batch)
  log(f"done: {n} rows matched in {time.time() - start:.0f}s")


def batch_latency(lines):
  """p50/p95 of each service in a batch of output lines, for the progress log."""
  out = []
  for i, label in ((len(OUT_COLS) - 2, "clb"), (len(OUT_COLS) - 1, "gbif")):
    ms = sorted(float(v) for v in (line.split("\t")[i] for line in lines) if v)
    if ms:
      out.append(f"{label} p50 {percentile(ms, 50):.1f} p95 {percentile(ms, 95):.1f} ms")
  return ", " + ", ".join(out) if out else ""


# ---------------------------------------------------------------- report
def none_current(r):
  if "_live_type" in r:  # a live answer: a match to a domain or realm has no kingdom
    return not r["cur_taxonkey"]
  return not r["cur_taxonkey"] or "TAXON_MATCH_NONE" in r["cur_issues"] or r["cur_kingdomkey"] == "0"


def gbif_type(r):
  if none_current(r):
    return "NONE"
  if r.get("_live_type"):
    return r["_live_type"]
  issues = r["cur_issues"]
  for t in ("FUZZY", "HIGHERRANK", "AGGREGATE"):
    if "TAXON_MATCH_" + t in issues:
      return t
  return "EXACT"


def categorise(r):
  if r["clb_error"]:
    return "CLB_ERROR"
  cur, clb = not none_current(r), bool(r["clb_usageKey"])
  if not cur and not clb:
    return "SAME_NONE"
  if not clb:
    return "CLB_NONE_FUZZY" if gbif_type(r) == "FUZZY" else "CLB_NONE"
  if not cur:
    return "GBIF_NONE"
  if r["cur_taxonkey"] == r["clb_usageKey"]:
    return "SAME"
  if r["cur_acceptedtaxonkey"] and r["cur_acceptedtaxonkey"] == r["clb_acceptedKey"]:
    return "SAME_ACCEPTED"
  cur_keys = {r["cur_" + rk + "key"] for rk in RANKS} - {""}
  clb_keys = {r["clb_" + rk + "Key"] for rk in RANKS} - {""}
  if r["cur_taxonkey"] in clb_keys or r["cur_acceptedtaxonkey"] in clb_keys:
    return "CLB_FINER"
  if r["clb_usageKey"] in cur_keys or r["clb_acceptedKey"] in cur_keys:
    return "CLB_COARSER"
  for rk in RANKS:
    a, b = r["cur_" + rk + "key"], r["clb_" + rk + "Key"]
    if a and b and a != b:
      return "DIFF_" + rk.upper()
  return "DIFF_OTHER"


def read_verify(path):
  live = {}
  if path:
    for rec in read_tsv(path):
      live[rec["row"]] = rec
  return live


def live_answer(r, prefix="gbif_"):
  """The live GBIF answer stored in a match result row, None if GBIF was not asked or failed."""
  if not r.get(prefix + "matchType") or r.get(prefix + "error"):
    return None
  return {f: r[prefix + f] for f in MATCH_FIELDS}


def apply_live(r, v):
  """Replaces the stored GBIF interpretation by the live, id free GBIF answer v (MATCH_FIELDS keys)."""
  r["_stored_taxonkey"] = r["cur_taxonkey"]
  r["cur_taxonkey"] = v["usageKey"]
  r["cur_acceptedtaxonkey"] = v["acceptedKey"]
  for rk in RANKS:
    r["cur_" + rk + "key"] = v[rk + "Key"]
  r["cur_scientificname"] = v["usageName"]
  r["cur_acceptedscientificname"] = v["acceptedName"]
  r["cur_taxonrank"] = v["usageRank"]
  r["cur_issues"] = "" if v["usageKey"] else "TAXON_MATCH_NONE"
  r["_live_type"] = v["matchType"] if v["usageKey"] else ""


def verbatim_label(r):
  name = r["v_scientificname"] or " ".join(x for x in (r["v_genericname"], r["v_specificepithet"], r["v_infraspecificepithet"]) if x)
  if r["v_scientificnameauthorship"] and r["v_scientificnameauthorship"] not in name:
    name += " " + r["v_scientificnameauthorship"]
  cl = " > ".join(x for x in (r["v_kingdom"], r["v_phylum"], r["v_class"], r["v_order"], r["v_family"], r["v_genus"]) if x)
  return name, cl


def cmd_report(a):
  os.makedirs(a.out, exist_ok=True)
  live = read_verify(a.verify)
  rows = Counter()
  occ = Counter()
  occ_id = Counter()
  cross = Counter()  # (gbif type, clb type) -> occurrences
  by_kingdom = defaultdict(Counter)  # kingdom -> category -> occurrences
  names = {}  # COL id -> name, both sides use the same release
  top = defaultdict(list)  # category -> heap of (occ, row)
  names_by_cat = defaultdict(Counter)  # category -> verbatim name -> occurrences
  total_occ, verified = 0, 0
  stale = Counter()  # id_flag -> occurrences whose stored interpretation differs from live GBIF
  lat = Latency()
  diff_path = os.path.join(a.out, "diff.tsv")
  with open(diff_path, "w", encoding="utf-8") as diff:
    diff.write("\t".join(["category", "verified_live"] + OUT_COLS + ["gbif_url", "clb_url"]) + "\n")
    for r in read_tsv(a.proposed):
      n = int(r["occurrences"] or 0)
      v = live_answer(r) or live_answer(live.get(r["row"]) or {}, prefix="")
      if v:
        stored_none = none_current(r)
        stored = r["cur_taxonkey"]
        apply_live(r, v)
        verified += 1
        if (stored_none and r["cur_taxonkey"]) or (not stored_none and stored != r["cur_taxonkey"]):
          stale[r["id_flag"]] += n
      cat = categorise(r)
      lat.add(r)
      rows[cat] += 1
      occ[cat] += n
      total_occ += n
      if r["id_flag"] == "1":
        occ_id[cat] += n
      cross[(gbif_type(r), r["clb_matchType"] or ("ERROR" if r["clb_error"] else "NONE"))] += n
      for rk in RANKS:
        if r["clb_" + rk + "Key"]:
          names[r["clb_" + rk + "Key"]] = r["clb_" + rk + "Name"]
      kingdom = r["clb_kingdomName"] or names.get(r["cur_kingdomkey"]) or r["cur_kingdomkey"] or r["v_kingdom"] or "?"
      by_kingdom[kingdom][cat] += n
      if cat in AGREE:
        continue
      params = match_params(r)
      diff.write("\t".join([cat, "1" if v else "0"] + [r.get(c, "") for c in OUT_COLS]
                           + [url(GBIF_API, params, gbif=True), url(a.base, params)]) + "\n")
      name, cl = verbatim_label(r)
      names_by_cat[cat][name] += n
      h = top[cat]
      item = (n, int(r["row"]), {k: r[k] for k in r} | {"_name": name, "_cl": cl, "_params": params, "_live": bool(v)})
      if len(h) < a.top:
        heapq.heappush(h, item)
      elif n > h[0][0]:
        heapq.heapreplace(h, item)
  sort_tsv(diff_path)
  if os.path.exists(meta_path(a.proposed)):
    with open(meta_path(a.proposed), encoding="utf-8") as f:
      meta = json.load(f)
  else:
    # a match result from before the metadata was kept: ask the CLB server now, which may have changed since
    meta = {"clb": fetch_meta(a.base, False), "gbif": None, "fetched_at_report": True}
  log(f"release CLB {release_of(meta.get('clb'))}, GBIF {release_of(meta.get('gbif'))}")
  write_html(a, rows, occ, occ_id, total_occ, cross, by_kingdom, top, names_by_cat, names, verified, stale, meta, lat)
  log(f"wrote {diff_path} and {os.path.join(a.out, 'report.html')}")


class Latency:
  """The call durations of a match result, per service, overall and by the CLB match type of the row."""
  SERVICES = (("clb", "CLB /match/gbif"), ("gbif", "GBIF matching-ws"))
  SLOWEST = 25

  def __init__(self):
    self.all = {s: array.array("d") for s, _ in self.SERVICES}
    self.by_type = {s: defaultdict(lambda: array.array("d")) for s, _ in self.SERVICES}
    self.slowest = {s: [] for s, _ in self.SERVICES}  # heaps of (ms, row, name, params)

  def add(self, r):
    for s, _ in self.SERVICES:
      v = r.get(s + "_ms")
      if not v or r.get(s + "_error"):
        continue
      ms = float(v)
      self.all[s].append(ms)
      self.by_type[s][r["clb_matchType"] or "NONE"].append(ms)
      h = self.slowest[s]
      if len(h) < self.SLOWEST or ms > h[0][0]:
        item = (ms, int(r["row"]), verbatim_label(r)[0], match_params(r))
        (heapq.heappush if len(h) < self.SLOWEST else heapq.heapreplace)(h, item)

  def __bool__(self):
    return any(len(v) for v in self.all.values())

  @staticmethod
  def stats(values):
    v = sorted(values)
    return {"n": len(v), "mean": sum(v) / len(v) if v else None, "p50": percentile(v, 50), "p90": percentile(v, 90),
            "p95": percentile(v, 95), "p99": percentile(v, 99), "p999": percentile(v, 99.9), "max": v[-1] if v else None}


def sort_tsv(path):
  """Sorts the diff by occurrences, descending, keeping the header. Uses unix sort for big files."""
  tmp = path + ".sorted"
  col = OUT_COLS.index("occurrences") + 3  # 1 based, after category and verified_live
  env = dict(os.environ, LC_ALL="C")
  try:
    with open(tmp, "wb") as out:
      subprocess.run(["head", "-n", "1", path], stdout=out, check=True)
      tail = subprocess.Popen(["tail", "-n", "+2", path], stdout=subprocess.PIPE)
      subprocess.run(["sort", "-t", "\t", f"-k{col},{col}nr", "-S", "1G"], stdin=tail.stdout, stdout=out, env=env, check=True)
      tail.wait()
    os.replace(tmp, path)
  except Exception as e:
    log(f"could not sort {path}: {e}")


def release_html(meta):
  """The release both services match against, first thing in the report."""
  e = html.escape
  clb, gbif = release_of(meta.get("clb")), release_of(meta.get("gbif"))
  rel = clb or gbif
  if rel is None:
    return "<p class=bad><b>Release unknown</b>: no metadata of the matched services.</p>\n"
  key, alias, title, usages = rel
  usages = f", {usages:,} name usages" if isinstance(usages, int) else ""
  out = [f"<p class=release><b>Release {e(str(alias or ''))} - ChecklistBank dataset "
         f"<a href='https://www.checklistbank.org/dataset/{e(str(key))}'>{e(str(key))}</a></b> "
         f"({e(str(title or ''))}{usages})"]
  if gbif and clb and gbif[0] != clb[0]:
    out.append(f" <span class=bad>but GBIF matched against dataset {e(str(gbif[0]))} {e(str(gbif[1] or ''))}</span>")
  elif gbif:
    out.append(", indexed by both services")
  elif meta.get("fetched_at_report"):
    out.append(", read from the CLB server when the report was written, not when it matched")
  if meta.get("captured_after_run"):
    out.append(f" <span class=muted>(metadata captured {e(str(meta['captured_after_run']))}, after the match run)</span>")
  out.append(".<br><span class=muted>")
  for label, s in (("CLB", meta.get("clb")), ("GBIF matching-ws", meta.get("gbif"))):
    if s:
      m = s.get("metadata") or {}
      sha = ((m.get("buildInfo") or {}).get("sha") or "")[:9]
      out.append(f"{label}: <code>{e(s.get('base') or '')}</code>"
                 + (f" build {e(sha)}" if sha else "") + (f" index created {e(str(m.get('created', '')))}" if m else "")
                 + (f" <span class=bad>{e(s.get('error') or '')}</span>" if s.get("error") else "") + "<br>")
  out.append("</span></p>\n")
  return "".join(out)


def latency_html(lat, a):
  if not lat:
    return ""
  e = html.escape
  cols = ["n", "mean", "p50", "p90", "p95", "p99", "p999", "max"]

  def cells(st):
    return "".join(f"<td class=n>{st[c]:,}</td>" if c == "n" else
                   f"<td class=n>{'' if st[c] is None else f'{st[c]:.1f}'}</td>" for c in cols)

  head = "".join(f"<th>{'p99.9' if c == 'p999' else c}</th>" for c in cols)
  p = ["<h2 id=latency>Latency (ms)</h2>\n<p class=muted>Each call timed on its own, from sending the request to reading "
       "the whole response, without retries; failed calls left out. The two services were asked one after the other per "
       "row, by as many rows at once as the match run had threads, on the same machine as the client: these are the "
       "times of each service under that shared load, not of either service alone, nor its throughput.</p>\n"]
  p.append(f"<div class=wrap><table>\n<tr><th>Service</th>{head}</tr>\n")
  for s, label in lat.SERVICES:
    if lat.all[s]:
      p.append(f"<tr><td>{e(label)}</td>{cells(lat.stats(lat.all[s]))}</tr>\n")
  p.append("</table></div>\n")
  for s, label in lat.SERVICES:
    if not lat.all[s]:
      continue
    p.append(f"<h3>{e(label)} by CLB match type</h3>\n<div class=wrap><table>\n<tr><th>CLB match type</th>{head}</tr>\n")
    for t, v in sorted(lat.by_type[s].items(), key=lambda kv: -len(kv[1])):
      p.append(f"<tr><td>{e(t)}</td>{cells(lat.stats(v))}</tr>\n")
    p.append("</table></div>\n")
    p.append(f"<details><summary>{e(label)}: the {len(lat.slowest[s])} slowest inputs</summary><table>\n"
             "<tr><th>ms</th><th>Verbatim name</th><th>Links</th></tr>\n")
    for ms, _, name, params in sorted(lat.slowest[s], key=lambda t: -t[0]):
      p.append(f"<tr><td class=n>{ms:,.1f}</td><td>{e(name)}</td><td><a href='{e(url(GBIF_API, params, gbif=True))}'>gbif</a> "
               f"<a href='{e(url(a.base, params))}'>clb</a></td></tr>\n")
    p.append("</table></details>\n")
  return "".join(p)


def write_html(a, rows, occ, occ_id, total_occ, cross, by_kingdom, top, names_by_cat, names, verified, stale, meta, lat):
  e = html.escape
  total_rows = sum(rows.values())

  def pct(x, total):
    return f"{100.0 * x / total:.2f}%" if total else ""

  # both services answer with ids of the same COL release, so every id links to its taxon page
  rel = release_of(meta.get("clb")) or release_of(meta.get("gbif"))

  def taxon(key):
    if not key:
      return ""
    if not rel:
      return f"<code>{e(key)}</code>"
    href = f"https://www.checklistbank.org/dataset/{urllib.parse.quote(str(rel[0]))}/taxon/{urllib.parse.quote(key, safe='')}"
    return f"<a href='{e(href)}'><code>{e(key)}</code></a>"

  p = []
  p.append("""<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>GBIF Match Impact</title>
<style>
:root{--bg:#fff;--fg:#1d1d1f;--muted:#6e6e73;--line:#e5e5ea;--accent:#0a5cad;--bad:#b3261e;--card:#f6f6f8}
@media (prefers-color-scheme: dark){:root:not([data-theme="light"]){--bg:#141416;--fg:#ececf0;--muted:#a0a0a8;
--line:#2c2c30;--accent:#7fb2ff;--bad:#ff8a80;--card:#1d1d21}}
:root[data-theme="dark"]{--bg:#141416;--fg:#ececf0;--muted:#a0a0a8;--line:#2c2c30;--accent:#7fb2ff;--bad:#ff8a80;--card:#1d1d21}
body{background:var(--bg);color:var(--fg);font:14px/1.45 -apple-system,system-ui,sans-serif;margin:0 auto;
max-width:1200px;padding:16px}
h1{font-size:22px}h2{font-size:18px;margin-top:32px;border-bottom:1px solid var(--line)}h3{font-size:15px}
table{border-collapse:collapse;width:100%;margin:8px 0}td,th{border-bottom:1px solid var(--line);padding:4px 6px;
text-align:left;vertical-align:top}th{color:var(--muted);font-weight:600}td.n{text-align:right;font-variant-numeric:tabular-nums}
.wrap{overflow-x:auto}code{font-size:12px;color:var(--muted)}a{color:var(--accent)}.bad{color:var(--bad)}
.muted{color:var(--muted)}.release{background:var(--card);border-radius:6px;padding:8px 12px}details{background:var(--card);border-radius:6px;padding:6px 10px;margin:8px 0}
</style></head><body>
""")
  p.append("<h1>GBIF matching-ws vs CLB matcher</h1>\n")
  p.append(release_html(meta))
  p.append(f"<p class=muted>{total_rows:,} distinct verbatim inputs with {total_occ:,} occurrences, "
           f"compared by name only against COL checklist <code>{COL_CHECKLIST}</code>. "
           f"GBIF's answer is live and id free for {verified:,} rows, the stored occurrence interpretation for the rest. "
           f"For {sum(stale.values()):,} occurrences the stored interpretation differs from live GBIF, "
           f"{stale['1']:,} of them possibly matched by id. "
           f"Generated {time.strftime('%Y-%m-%d %H:%M')}.</p>\n")

  p.append("<h2>Categories</h2>\n<div class=wrap><table>\n<tr><th>Category</th><th>Meaning</th><th>Inputs</th>"
           "<th>Occurrences</th><th>Share</th><th>Possibly id matched by GBIF</th></tr>\n")
  for cat, meaning in CATEGORIES:
    if rows[cat]:
      cls = " class=bad" if cat.startswith("DIFF_KINGDOM") else ""
      p.append(f"<tr><td{cls}><a href='#{cat}'>{cat}</a></td><td>{e(meaning)}</td><td class=n>{rows[cat]:,}</td>"
               f"<td class=n>{occ[cat]:,}</td><td class=n>{pct(occ[cat], total_occ)}</td>"
               f"<td class=n>{occ_id[cat]:,}</td></tr>\n")
  p.append("</table></div>\n")

  p.append("<h2>Match types (occurrences)</h2>\n")
  gtypes = sorted({g for g, _ in cross})
  ctypes = sorted({c for _, c in cross})
  p.append("<div class=wrap><table>\n<tr><th>GBIF \\ CLB</th>" + "".join(f"<th>{e(c)}</th>" for c in ctypes) + "</tr>\n")
  for g in gtypes:
    p.append(f"<tr><th>{e(g)}</th>" + "".join(f"<td class=n>{cross[(g, c)]:,}</td>" for c in ctypes) + "</tr>\n")
  p.append("</table></div>\n")

  p.append(latency_html(lat, a))

  p.append("<h2>Disagreement by kingdom (occurrences)</h2>\n")
  shown = [c for c, _ in CATEGORIES if c not in AGREE and rows[c]]
  p.append("<div class=wrap><table>\n<tr><th>Kingdom</th><th>Total</th>" + "".join(f"<th>{c}</th>" for c in shown) + "</tr>\n")
  for k, cnt in sorted(by_kingdom.items(), key=lambda kv: -sum(kv[1].values())):
    tot = sum(cnt.values())
    p.append(f"<tr><td>{e(k)}</td><td class=n>{tot:,}</td>"
             + "".join(f"<td class=n>{cnt[c]:,}</td>" for c in shown) + "</tr>\n")
  p.append("</table></div>\n")

  for cat, meaning in CATEGORIES:
    if cat in AGREE or not top.get(cat):
      continue
    p.append(f"<h2 id='{cat}'>{cat}</h2>\n<p class=muted>{e(meaning)}. {rows[cat]:,} inputs, {occ[cat]:,} occurrences."
             f" Top {len(top[cat])} inputs by occurrences.</p>\n")
    p.append("<div class=wrap><table>\n<tr><th>Occ.</th><th>Verbatim name</th><th>Verbatim classification</th>"
             "<th>GBIF</th><th>CLB</th><th>Links</th></tr>\n")
    for n, _, r in sorted(top[cat], key=lambda t: -t[0]):
      gb = (f"{e(r['cur_scientificname'] or '-')} {taxon(r['cur_taxonkey'])} "
            f"<span class=muted>{e(gbif_type(r))} {e(r['cur_taxonrank'])}</span>")
      if r["cur_acceptedtaxonkey"] and r["cur_acceptedtaxonkey"] != r["cur_taxonkey"]:
        gb += f"<br><span class=muted>= {e(r['cur_acceptedscientificname'])} {taxon(r['cur_acceptedtaxonkey'])}</span>"
      if r["id_flag"] == "1":
        gb += "<br><span class=muted>possibly id matched</span>"
      if r["_live"]:
        gb += "<br><span class=muted>live</span>"
        if r.get("_stored_taxonkey") and r["_stored_taxonkey"] != r["cur_taxonkey"]:
          gb += f"<br><span class=muted>stored: {taxon(r['_stored_taxonkey'])}</span>"
      cb = (f"{e(r['clb_usageName'] or '-')} {taxon(r['clb_usageKey'])} "
            f"<span class=muted>{e(r['clb_matchType'])} {e(r['clb_usageRank'])} {e(r['clb_confidence'])}</span>")
      if r["clb_acceptedKey"] and r["clb_acceptedKey"] != r["clb_usageKey"]:
        cb += f"<br><span class=muted>= {e(r['clb_acceptedName'])} {taxon(r['clb_acceptedKey'])}</span>"
      if r["clb_note"]:
        cb += f"<br><span class=muted>{e(r['clb_note'])}</span>"
      if r["clb_error"]:
        cb += f"<br><span class=bad>{e(r['clb_error'])}</span>"
      links = (f"<a href='{e(url(GBIF_API, r['_params'], gbif=True))}'>gbif</a> "
               f"<a href='{e(url(a.base, r['_params']))}'>clb</a>")
      p.append(f"<tr><td class=n>{n:,}</td><td>{e(r['_name'])}</td><td class=muted>{e(r['_cl'])}</td>"
               f"<td>{gb}</td><td>{cb}</td><td>{links}</td></tr>\n")
    p.append("</table></div>\n")
    common = names_by_cat[cat].most_common(30)
    p.append("<details><summary>Most frequent verbatim names</summary><table>\n")
    for name, n in common:
      p.append(f"<tr><td>{e(name)}</td><td class=n>{n:,}</td></tr>\n")
    p.append("</table></details>\n")
  p.append("</body></html>\n")
  with open(os.path.join(a.out, "report.html"), "w", encoding="utf-8") as f:
    f.writelines(p)  # one line per table row, the download host chokes on very long lines


# ---------------------------------------------------------------- verify
def cmd_verify(a):
  client = Client(GBIF_API)
  todo = []
  for r in read_tsv(a.diff):
    if len(todo) < a.top or (a.id_rows and r["id_flag"] == "1"):
      todo.append(r)
  log(f"re-asking api.gbif.org for {len(todo)} rows")

  def work(r):
    params = match_params(r) + [("checklistKey", COL_CHECKLIST)]
    resp, err = client.get("/v2/species/match?" + urllib.parse.urlencode(params))
    m = parse_match(resp)
    return "\t".join([r["row"]] + [m[f] for f in MATCH_FIELDS] + [clean(err or "")])

  with open(a.out, "w", encoding="utf-8") as out, concurrent.futures.ThreadPoolExecutor(a.threads) as ex:
    out.write("\t".join(["row"] + MATCH_FIELDS + ["error"]) + "\n")
    for i, line in enumerate(ex.map(work, todo), start=1):
      out.write(line + "\n")
      if i % 500 == 0:
        log(f"{i} verified")
  log(f"wrote {a.out}")


# ---------------------------------------------------------------- sample & bench
def cmd_sample(a):
  """Writes one query string per line, without checklistKey: every input of a match result in random order
  (--weight rows) or --size inputs drawn with replacement in proportion to their occurrences (--weight occurrences)."""
  queries, weights = [], []
  for r in read_tsv(a.proposed):
    params = match_params(r)
    if params:
      queries.append(urllib.parse.urlencode(params))
      weights.append(int(r["occurrences"] or 0))
  rnd = random.Random(a.seed)
  if a.weight == "rows":
    rnd.shuffle(queries)
    picked = queries[:a.size] if a.size else queries
  else:
    picked = rnd.choices(queries, weights=weights, k=a.size or len(queries))
  with open(a.out, "w", encoding="utf-8") as f:
    for q in picked:
      f.write(q + "\n")
  log(f"wrote {len(picked):,} queries of {len(queries):,} inputs, {len(set(picked)):,} distinct, to {a.out}")


def bench_path(target, base, query):
  prefix = urllib.parse.urlparse(base).path.rstrip("/")
  q = query + "&" + urllib.parse.urlencode([("checklistKey", COL_CHECKLIST)])
  return prefix + ("/v2/species/match?" if target == "gbif" else "/match/gbif?") + q


def bench_process(args):
  """One load generating process: threads each send a request after the last, closed loop, and keep the duration
  in microseconds of every one that started after the warmup and ended before the deadline."""
  target, base, sample, threads, warmup, duration, seed = args
  with open(sample, encoding="utf-8") as f:
    queries = [line.rstrip("\n") for line in f if line.strip()]
  client = Client(base)
  t_start = time.perf_counter()
  t_measure, t_end = t_start + warmup, t_start + warmup + duration
  results = []

  def run(i):
    rnd = random.Random(seed * 1000 + i)
    times, errors, statuses = array.array("q"), 0, Counter()
    while True:
      path = bench_path(target, base, rnd.choice(queries))
      t0 = time.perf_counter()
      if t0 >= t_end:
        break
      try:
        c = client.conn()
        c.request("GET", path, headers={"Accept": "application/json", "User-Agent": "clb-gbif-impact-bench"})
        r = c.getresponse()
        r.read()
        status = r.status
      except Exception as e:
        status = type(e).__name__
        client.conn(fresh=True)
      t1 = time.perf_counter()
      if t0 >= t_measure and t1 <= t_end:
        if status == 200:
          times.append(int((t1 - t0) * 1e6))
        else:
          errors += 1
          statuses[str(status)] += 1
    results.append((times, errors, statuses))

  ts = [threading.Thread(target=run, args=(i,)) for i in range(threads)]
  for t in ts:
    t.start()
  for t in ts:
    t.join()
  times = array.array("q")
  errors, statuses = 0, Counter()
  for t, e, st in results:
    times.extend(t)
    errors += e
    statuses.update(st)
  return times.tobytes(), errors, dict(statuses)


def rss_mb(pid):
  if not pid:
    return ""
  try:
    out = subprocess.run(["ps", "-o", "rss=", "-p", str(pid)], capture_output=True, text=True).stdout.strip()
    return f"{int(out) / 1024:.0f}" if out else ""
  except Exception:
    return ""


BENCH_COLS = ["started", "target", "base", "sample", "concurrency", "processes", "duration_s", "requests", "errors",
              "rps", "mean_ms", "p50_ms", "p90_ms", "p95_ms", "p99_ms", "p999_ms", "max_ms", "rss_mb", "label"]


def cmd_bench(a):
  """Closed loop load of one service: per concurrency level, a warmup, then requests timed for --duration seconds."""
  levels = [int(x) for x in a.concurrency.split(",")]
  meta = fetch_meta(a.base, a.target == "gbif")
  if meta["error"]:
    sys.exit(f"{a.base} does not answer its metadata: {meta['error']}")
  log(f"{a.target} at {a.base}, release {release_of(meta)}")
  new = not os.path.exists(a.out)
  with open(a.out, "a", encoding="utf-8") as out:
    if new:
      out.write("\t".join(BENCH_COLS) + "\n")
    for c in levels:
      procs = max(1, min(c, a.processes))
      threads = [c // procs + (1 if i < c % procs else 0) for i in range(procs)]
      started = time.strftime("%Y-%m-%d %H:%M:%S")
      with multiprocessing.get_context("spawn").Pool(procs) as pool:
        res = pool.map(bench_process, [(a.target, a.base, a.sample, t, a.warmup, a.duration, a.seed + i)
                                       for i, t in enumerate(threads)])
      us = array.array("q")
      errors, statuses = 0, Counter()
      for b, e, st in res:
        part = array.array("q")
        part.frombytes(b)
        us.extend(part)
        errors += e
        statuses.update(st)
      ms = sorted(x / 1000 for x in us)
      st = Latency.stats(ms)
      row = {"started": started, "target": a.target, "base": a.base, "sample": os.path.basename(a.sample),
             "concurrency": c, "processes": procs, "duration_s": a.duration, "requests": len(ms), "errors": errors,
             "rps": f"{len(ms) / a.duration:.0f}", "rss_mb": rss_mb(a.pid), "label": a.label or ""}
      for k in ("mean", "p50", "p90", "p95", "p99", "p999", "max"):
        row[k + "_ms"] = "" if st[k] is None else f"{st[k]:.2f}"
      out.write("\t".join(str(row[k]) for k in BENCH_COLS) + "\n")
      out.flush()
      log(f"c={c}: {row['rps']}/s, p50 {row['p50_ms']} p95 {row['p95_ms']} p99 {row['p99_ms']} max {row['max_ms']} ms, "
          f"{errors} errors{' ' + str(dict(statuses)) if statuses else ''}{', rss ' + row['rss_mb'] + ' MB' if row['rss_mb'] else ''}")


def main():
  ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
  sub = ap.add_subparsers(dest="cmd", required=True)
  m = sub.add_parser("match", help="match the verbatim names of a GBIF download against a CLB matching server")
  m.add_argument("input", help="GBIF SQL_TSV_ZIP download, or its unzipped TSV")
  m.add_argument("--out", default="proposed.tsv")
  m.add_argument("--base", default="http://localhost:8080", help="CLB matching server")
  m.add_argument("--gbif", help="GBIF matching-ws to ask live as well, e.g. https://api.gbif.org or a local container")
  m.add_argument("--min-occurrences", type=int, default=1)
  m.add_argument("--threads", type=int, default=16)
  m.add_argument("--limit", type=int, help="stop after this many input rows, for trials")
  m.add_argument("--checklist-key", default=COL_CHECKLIST, help="sent as checklistKey, the CLB server rejects any other")
  r = sub.add_parser("report", help="categorise a match result and write diff.tsv and report.html")
  r.add_argument("proposed")
  r.add_argument("--out", default="report")
  r.add_argument("--base", default="http://localhost:8080", help="CLB matching server, for the debug links")
  r.add_argument("--verify", help="verify.tsv to replace the stored GBIF interpretation by live answers")
  r.add_argument("--top", type=int, default=50, help="inputs listed per category")
  v = sub.add_parser("verify", help="re-ask live api.gbif.org for the top differing rows, without ids")
  v.add_argument("diff", help="diff.tsv of a report, sorted by occurrences")
  v.add_argument("--out", default="verify.tsv")
  v.add_argument("--top", type=int, default=500)
  v.add_argument("--id-rows", action="store_true", help="also every row GBIF may have matched by id")
  v.add_argument("--threads", type=int, default=4)
  s = sub.add_parser("sample", help="query strings for bench, drawn from the inputs of a match result")
  s.add_argument("proposed", help="a match result, proposed.tsv")
  s.add_argument("--out", default="queries.txt")
  s.add_argument("--weight", choices=["rows", "occurrences"], default="rows",
                 help="rows: every distinct input once, occurrences: drawn in proportion to their occurrences")
  s.add_argument("--size", type=int, help="number of queries, default all inputs")
  s.add_argument("--seed", type=int, default=1)
  b = sub.add_parser("bench", help="load one service alone at fixed concurrency levels")
  b.add_argument("sample", help="query strings written by sample")
  b.add_argument("--target", choices=["clb", "gbif"], required=True, help="clb: /match/gbif, gbif: /v2/species/match")
  b.add_argument("--base", required=True)
  b.add_argument("--concurrency", default="1,4,16,32,64", help="comma separated levels, each a closed loop of that many")
  b.add_argument("--duration", type=int, default=60, help="seconds measured per level")
  b.add_argument("--warmup", type=int, default=10, help="seconds per level before measuring")
  b.add_argument("--processes", type=int, default=max(1, (os.cpu_count() or 2) // 2),
                 help="load generating processes, so the client is not limited by one interpreter")
  b.add_argument("--pid", type=int, help="server process whose RSS is recorded after each level")
  b.add_argument("--label", help="free text kept with each result line, e.g. cold or warm")
  b.add_argument("--seed", type=int, default=1)
  b.add_argument("--out", default="bench.tsv")
  a = ap.parse_args()
  {"match": cmd_match, "report": cmd_report, "verify": cmd_verify, "sample": cmd_sample, "bench": cmd_bench}[a.cmd](a)


if __name__ == "__main__":
  main()
