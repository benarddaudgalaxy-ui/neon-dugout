#!/usr/bin/env python3
"""Download eFootball player data from pesdb.net and convert it for Squad Sync (PES 2014 PSP).

Writes data/players.json (rows in the Squad Sync format) and data/players_meta.json.
Runs weekly from GitHub Actions; it reads one table page at a time with a pause between pages.
Usage: python3 scripts/update_players.py [--leagues 4,12,...] [--out data]
"""
import argparse, gzip, html, http.cookiejar, json, os, re, sys, time, urllib.parse, urllib.request
from datetime import datetime, timezone

HERE = os.path.dirname(os.path.abspath(__file__))
BASE = 'https://pesdb.net/efootball/players/'
UA = 'Mozilla/5.0 (compatible; NeonDugout-SquadSync/1.0; weekly player list for a PES 2014 PSP patch)'
PAUSE = 3.0

# pesdb league filter values -> label used in the list
LEAGUES = {
    4: 'England (Premier League)', 5: 'England (Championship)', 12: 'Spain (Liga BBVA)', 13: 'Spain (Segunda)',
    10: 'Italy (Serie A)', 11: 'Italy (Serie B)', 7: 'France (Ligue 1)', 8: 'France (Ligue 2)',
    3: 'Netherlands (Eredivisie)', 15: 'Portugal (Liga)', 18: 'Brazil (Série A)', 1: 'Scotland (Premiership)',
    6: 'Belgium (Pro League)', 14: 'Turkey (Süper Lig)', 9: 'Switzerland', 2: 'Denmark', 16: 'Other Europe',
    22: 'USA (MLS)', 21: 'Argentina', 0: 'Other', 48: 'Free Agent',
}
COLS = ["id", "pos", "name", "shirt_name", "team_name", "league", "nationality", "height", "weight", "age", "foot",
        "condition", "overall_rating", "playing_style", "gk", "cb", "lb", "rb", "dmf", "cmf", "lmf", "rmf", "amf", "lwf",
        "rwf", "ss", "cf", "offensive_awareness", "ball_control", "dribbling", "tight_possession", "low_pass",
        "lofted_pass", "finishing", "heading", "set_piece_taking", "curl", "defensive_awareness", "tackling",
        "aggression", "defensive_engagement", "gk_awareness", "gk_catching", "gk_parrying", "gk_reflexes", "gk_reach",
        "speed", "acceleration", "kicking_power", "jumping", "physical_contact", "balance", "stamina",
        "weak_foot_usage", "weak_foot_accuracy", "form", "injury_resistance"]
POS = ['GK', 'CB', 'LB', 'RB', 'DMF', 'CMF', 'LMF', 'RMF', 'AMF', 'LWF', 'RWF', 'SS', 'CF']


def opener():
    jar = http.cookiejar.CookieJar()
    op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    op.addheaders = [('User-Agent', UA), ('Accept-Language', 'en')]
    op.open(BASE, timeout=60).read()
    pref = json.dumps({"view": "table", "columns": COLS}, separators=(',', ':'))
    jar.set_cookie(http.cookiejar.Cookie(0, 'pesdb_efootball_search', urllib.parse.quote(pref, safe=''), None, False,
                                         'pesdb.net', False, False, '/', True, False, None, False, None, None, {}))
    return op


def fetch(op, url, tries=4):
    for k in range(tries):
        try:
            return op.open(url, timeout=90).read().decode('utf-8', 'replace')
        except Exception as e:  # network hiccup or "too many requests": wait longer each time
            print('  retry', k + 1, e, flush=True)
            time.sleep((60 if '429' in str(e) else 10) * (k + 1))
    raise RuntimeError('could not load ' + url)


def scrape_league(op, lg):
    url = BASE + '?availability=standard&league%5B%5D=' + str(lg) + '&sort=overall_rating&order=desc'
    heads, rows, page, last = None, [], 1, 1
    while page <= last:
        for k in range(4):
            s = fetch(op[0], url + '&page=%d' % page)
            h = [html.unescape(x) for x in re.findall(r'data-copy-heading="([^"]*)"', s)]
            if 'Player ID' in h and 'Defensive Awareness' in h:
                break
            # the site forgot our column choice (cookie expired): start a fresh session and ask again
            print('  page %d came back without the stat columns, new session' % page, flush=True)
            time.sleep(20 * (k + 1))
            op[0] = opener()
        else:
            raise RuntimeError('stat columns missing on page %d' % page)
        m = re.search(r'Page \d+ of ([\d,]+)', s)
        last = int(m.group(1).replace(',', '')) if m else page
        if h:
            heads = h  # columns are read per page, so a page with a different layout still works
        if not heads:
            raise RuntimeError('no player table on page %d' % page)
        tb = s[s.find('<tbody'):s.find('</tbody>')]
        for tr in re.findall(r'<tr[^>]*>(.*?)</tr>', tb, re.S):
            v = [html.unescape(x) for x in re.findall(r'<td[^>]*data-copy-value="([^"]*)"', tr)]
            if v:
                rows.append(dict(zip(heads, v)))
        page += 1
        time.sleep(PAUSE)
    print(' ', LEAGUES.get(lg, lg), len(rows), 'players', flush=True)
    return rows


def num(x, d=50):
    try:
        return int(float(x))
    except Exception:
        return d


def convert(r, league, clubs):
    g = lambda k, d=50: num(r.get(k), d)
    att, dfa, gka = g('Attacking Awareness'), g('Defensive Awareness'), g('GK Awareness')
    form = r.get('Form', 'Standard')
    ovr = g('Overall Rating')
    ment = ovr + {'Unwavering': 5, 'Inconsistent': -7}.get(form, 0)
    stats = [
        att, dfa, round((g('Physical Contact') + g('Balance')) / 2 + 1e-9), g('Stamina'), g('Speed'), g('Acceleration'),
        round((g('Acceleration') + max(att, dfa, gka)) / 2 + 1e-9), round((g('Tight Possession') + g('Balance')) / 2 + 1e-9),
        g('Dribbling'), round((g('Dribbling') + g('Speed')) / 2 + 1e-9), g('Low Pass'),
        round(0.7 * g('Low Pass') + 0.3 * g('Kicking Power')), g('Lofted Pass'),
        round(0.7 * g('Lofted Pass') + 0.3 * g('Kicking Power')), g('Finishing'), g('Kicking Power'),
        round((g('Finishing') + g('Curl')) / 2 + 1e-9), g('Set Piece Taking'), g('Curl'), g('Heading'), g('Jumping'),
        round((g('Low Pass') + g('Defensive Engagement')) / 2 + 1e-9), g('Ball Control'), g('Aggression'),
        max(40, min(99, ment)),
        round((gka + g('GK Catching') + g('GK Parrying') + g('GK Reflexes') + g('GK Reach')) / 5),
    ]
    main = r.get('Primary Position', '')
    playA = [p for p in POS if r.get(p) == 'A' and p != main]
    club = r.get('Club', '') or 'Free Agent'
    foot = 'L' if r.get('Stronger Foot', '').lower().startswith('left') else 'R'
    return [r.get('Player Name', ''), r.get('Name Print', ''), clubs.get(club, club), r.get('Nationality', ''),
            g('Age'), g('Height (cm)', 180), g('Weight (kg)', 75), foot, main, ','.join(playA), ovr, league] + stats


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--leagues', default=','.join(str(k) for k in LEAGUES))
    ap.add_argument('--out', default=os.path.join(HERE, '..', 'data'))
    a = ap.parse_args()
    clubs = json.load(open(os.path.join(HERE, 'clubs.json'), encoding='utf-8'))
    op = [opener()]
    out, seen, counts = [], set(), {}
    for lg in [int(x) for x in a.leagues.split(',') if x.strip()]:
        try:
            rows = scrape_league(op, lg)
        except Exception as e:
            print('  skipped league', lg, e, flush=True)
            continue
        name = LEAGUES.get(lg, str(lg))
        n = 0
        for r in rows:
            pid = r.get('Player ID')
            if pid in seen:
                continue
            seen.add(pid)
            out.append(convert(r, name, clubs))
            n += 1
        counts[name] = n
        print('  kept', n, 'new players, total', len(out), flush=True)
    if len(out) < 2000:
        print('Too few players (%d); keeping the old list.' % len(out))
        sys.exit(1)
    os.makedirs(a.out, exist_ok=True)
    date = datetime.now(timezone.utc).strftime('%Y-%m-%d')
    body = {'v': 'pesdb ' + date, 'date': date, 'source': 'pesdb.net (eFootball)', 'count': len(out),
            'leagues': counts, 'rows': out}
    with open(os.path.join(a.out, 'players.json'), 'w', encoding='utf-8') as f:
        json.dump(body, f, ensure_ascii=False, separators=(',', ':'))
    meta = {k: v for k, v in body.items() if k != 'rows'}
    with open(os.path.join(a.out, 'players_meta.json'), 'w', encoding='utf-8') as f:
        json.dump(meta, f, ensure_ascii=False, indent=1)
    print('Wrote', len(out), 'players from', len(counts), 'leagues')


if __name__ == '__main__':
    main()
