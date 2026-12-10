"""Confirmed grid (light) state from the backup output, with hysteresis — pure, no I/O.

Why: a Venus E in UPS mode feeds its backup output only while the grid is absent, but a load on that output
(an inverter air conditioner, a fridge) regularly drops to 0 W on its own — the compressor pauses. «Backup output
0 W» therefore does NOT prove the grid is back. Rules (shared with the Android direct mode, keep in sync):

* light lost  — immediately, as soon as the backup output draws ≥ threshold W (but see «bypass» below);
* light back  — only when (a) ``ongrid_power`` < −50 W (the battery charges from the grid — impossible without it)
  or (b) the backup output stayed below the threshold for ≥ 5 consecutive minutes with no failed poll in between;
* otherwise the state stays OFF («Світла нема · навантаження зараз 0 Вт»).

Bypass (UPS pass-through): some firmwares/units report the backup-port load in ``offgrid_power`` even while the grid
is present and feeds that load through the station. Our fw148 Venus E reads 0 W there with the grid, so for it the
plain rule above holds; for the others it would show «Світла нема» all day. Hence:

* A — grid import beats backup draw: ``ongrid_power`` < −50 W means the grid is there, even if the backup output
  draws (``confirmed_by="grid_charging"``);
* B — the battery does not discharge while the backup output draws: during a draw the expected energy
  E = ∫offgrid dt (Wh) is compared with the observed drop D of ``bat_wh`` (Bat.GetStatus bat_capacity, ~5 Wh steps).
  E ≥ 30 Wh with D < 0.25·E → the load comes from the grid (``confirmed_by="bypass_no_discharge"``, back-dated to
  the start of the window). A real outage keeps OFF: D tracks E (it even exceeds it — conversion losses);
* either A or B learns ``bypass_load_seen`` (persisted per device by the caller). Once learned — or forced by
  ``bypass="yes"`` (MARSTEK_BYPASS_LOAD) — a new backup draw no longer means «no light» by itself: it is a
  *pending loss* (previous state kept) until the battery visibly discharges (D ≥ 10 Wh and D ≥ 0.4·E), then OFF,
  back-dated to the start of the window. ``ongrid`` ≈ 0 alone is NOT proof of an outage (a full battery in bypass
  does not import anything for itself);
* the window restarts after each decision, after ~120 Wh without one, when ``bat_wh`` rises above its start (a top-up
  finished: the drop is judged from the new level) or is missing, the grid port
  exports (``ongrid`` > +50 W: the battery pays for that too) or no answered draw came for ``WINDOW_MAX_GAP_SECONDS``
  (30 min). It survives failed polls, the phone's 15-min background polls and (light ON) load pauses ≤ 10 min — the
  energy E is integrated over the gaps — so a real outage seen only through sparse polls still turns the light OFF.
  ``bypass="no"`` is the legacy behaviour (immediate loss, nothing learned). ``bat_power`` is not used: some
  firmwares omit or misreport it.

Capacity resolution: some units report ``bat_capacity`` in whole SOC steps (rated/100 = 51.2 Wh on a 5.12 kWh Venus
E; at 200 W one step takes ~15 min), others in ~5 Wh steps. The tracker learns the resolution ``wh_res`` (≈ GCD of the
observed |Δ bat_wh|); ≥ 20 Wh = quantized, and the bypass thresholds scale with it: «no discharge» needs E ≥ 2 steps
(30 Wh is less than one step: a real outage looked like bypass between two steps and flipped the light back ON —
field report, Venus E 3.0 fw 151, «Світло є» for 40+ min of a real outage), a loss needs a drop of 2 steps (one step
is the 100→99 % standby top-up dip or hours of self-consumption under a pass-through draw) and D ≥ 0.4·E, the
inconclusive restart comes after 4 steps. A quantized loss is back-dated to where the backup energy since then ≈ D
(``_loss_start``), not to the window start (the window may have begun long before the outage, during the pass-through
draw).

Overload trip: the station's backup output trips on an instantaneous surge (Venus E: 2.5 kVA rated, 3.5 kVA for 10 s,
error 405). Pattern: the last backup reading was ≥ 500 W (or rising fast), then ≥ 1 poll without an answer, then the
device answers with 0 W. That is reported once and blocks rule (b): after a trip only grid charging proves the light.

A failed poll (no ES answer: ``offgrid`` is None) breaks a zero-load run; the confirmed state is kept.
"""
from __future__ import annotations

import math
from dataclasses import dataclass, replace

RETURN_CONFIRM_SECONDS = 300.0
GRID_CHARGE_W = -50.0              # ongrid_power below this = charging from the grid = the grid is present
TRIP_MIN_W = 500.0                 # last backup reading at/above this before a silent poll → suspected trip
TRIP_RISE_MIN_W, TRIP_RISE_STEP_W = 300.0, 150.0   # … or rising fast: ≥ 300 W and +150 W since the previous reading
DEFAULT_THRESHOLD_W = 5.0
DEFAULT_CONFIRM_GAP_SECONDS = 120.0  # a longer silence between two answers breaks a zero-load run
# Bypass detection (rule B / learned mode). bat_wh moves in ~5 Wh steps, so a decision needs several steps of signal:
BYPASS_WINDOW_WH = 30.0            # expected energy E (∫ backup W dt) needed before judging «no discharge»
BYPASS_MAX_DROP_RATIO = 0.25       # D < 0.25·E → the battery did not pay for the load → grid present (bypass)
DISCHARGE_MIN_WH = 10.0            # learned mode: an outage needs D ≥ 10 Wh (two capacity steps) …
DISCHARGE_MIN_RATIO = 0.4          # … and D ≥ 0.4·E
BYPASS_WINDOW_MAX_WH = 120.0       # an inconclusive window (0.25–0.4) restarts after this much expected energy
WINDOW_MAX_GAP_SECONDS = 1800.0    # the energy window survives gaps between answered draws up to this (15-min polls)
DRAW_PAUSE_MAX_SECONDS = 600.0     # light ON: a backup-load pause longer than this ends the window
GRID_EXPORT_W = 50.0               # ongrid above this = the battery also feeds the grid side → no loss decision
QUANTIZED_MIN_WH = 20.0            # capacity resolution at/above this = whole SOC steps (rated/100)
QUANTIZED_FLAT_STEPS = 2.0         # quantized: «no discharge» needs E ≥ this many steps with bat_wh flat
QUANTIZED_LOSS_STEPS = 2.0         # quantized: an outage needs a drop of this many steps (one = standby top-up dip)
QUANTIZED_MAX_STEPS = 4.0          # quantized: inconclusive window restarts after this many steps of E
RES_TOLERANCE_WH = 2.0             # |Δ bat_wh| within this of a multiple of the resolution is that multiple
WINDOW_POINTS = 64                 # (ts, E) points kept per window for the quantized back-dating
BYPASS_MODES = ("auto", "yes", "no")


def _num(value):
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return number if math.isfinite(number) else None


def confirm_gap_seconds(poll_seconds) -> float:
    """Longest pause between two polls that still counts as «consecutive» (≥ 120 s, 2.5 × the poll interval)."""
    poll = _num(poll_seconds) or 0.0
    return max(DEFAULT_CONFIRM_GAP_SECONDS, 2.5 * poll)


@dataclass(frozen=True)
class GridTracker:
    state: str | None = None            # confirmed: "on" / "off" / None (not known yet)
    off_since: float | None = None      # start of the current outage (backup output first drew power)
    on_since: float | None = None       # when the light was confirmed back (or first seen on)
    zero_since: float | None = None     # first sample of the current zero-load run while OFF
    last_ts: float | None = None        # last poll (answered or not)
    last_backup: float | None = None    # last answered backup-output reading (W)
    prev_backup: float | None = None
    failed_since_backup: bool = False   # a poll without an answer after last_backup
    tripped: bool = False               # suspected overload trip in this outage: only grid charging confirms the light
    trip_w: float | None = None
    trip_at: float | None = None
    confirmed_by: str | None = None     # "grid_charging" / "idle_5min" / "bypass_no_discharge" for the last return
    lost_by: str | None = None          # "backup_draw" (immediate) / "battery_discharge" (learned bypass mode)
    bypass_load_seen: bool = False      # learned: this unit reports backup load while the grid is present
    bypass_active: bool = False         # the current backup draw was attributed to the grid (rule A or B)
    draw_since: float | None = None     # start of the current energy window (backup drawing, bat_wh known)
    draw_start_wh: float | None = None  # bat_wh at draw_since
    draw_wh: float = 0.0                # expected energy E of the window (Wh)
    draw_last_ts: float | None = None   # last poll integrated into the window
    draw_last_w: float | None = None    # backup W at draw_last_ts (0 during a pause)
    draw_pause_since: float | None = None  # light ON: first poll of the current load pause inside the window
    draw_pts: tuple = ()                # ((ts, E), …) of the window, oldest first (≤ WINDOW_POINTS)
    wh_prev: float | None = None        # last answered bat_wh (any poll) — for the resolution
    wh_res: float | None = None         # learned bat_wh resolution (Wh): ≈ GCD of the observed steps


@dataclass(frozen=True)
class GridSignal:
    lost: bool = False                  # OFF confirmed at this poll (was ON or unknown)
    returned_at: float | None = None    # ON confirmed at this poll; time the light is considered back
    trip_w: float | None = None         # suspected overload trip detected at this poll (last backup W)
    pending: bool = False               # OFF, but the backup output reads < threshold now (load paused?)
    lost_at: float | None = None        # with ``lost``: when the light is considered gone (back-dated in bypass mode)
    pending_loss: bool = False          # learned bypass mode: the backup draws, the battery has not discharged yet


def normalize_bypass_mode(value) -> str:
    """MARSTEK_BYPASS_LOAD / app setting → auto / yes / no (unknown → auto)."""
    text = str(value or "").strip().lower()
    aliases = {"1": "yes", "true": "yes", "on": "yes", "0": "no", "false": "no", "off": "no"}
    text = aliases.get(text, text)
    return text if text in BYPASS_MODES else "auto"


def step(t: GridTracker | None, ts: float, offgrid_w, ongrid_w, bat_wh=None, *, threshold_w=DEFAULT_THRESHOLD_W,
         confirm_gap=DEFAULT_CONFIRM_GAP_SECONDS, bypass="auto") -> tuple[GridTracker, GridSignal]:
    """Feed one poll. ``offgrid_w`` None = the battery did not answer ES.GetStatus (failed poll).

    ``bat_wh``: stored energy (Bat.GetStatus bat_capacity) for the bypass check; ``bypass``: auto / yes / no.
    """
    t = t or GridTracker()
    ts = float(ts)
    offgrid, ongrid, wh = _num(offgrid_w), _num(ongrid_w), _num(bat_wh)
    threshold = float(threshold_w)
    mode = normalize_bypass_mode(bypass)
    wh_prev = t.wh_prev if wh is None else wh
    if wh is not None and t.wh_prev is not None and abs(wh - t.wh_prev) > 0.5:
        res = merge_resolution(t.wh_res, abs(wh - t.wh_prev))
        if res != t.wh_res:
            t = replace(t, wh_res=res)
    if offgrid is None:  # failed poll: breaks a zero-load run; the energy window survives (gap-tolerant)
        return (replace(t, zero_since=None, failed_since_backup=True, last_ts=ts, wh_prev=wh_prev),
                GridSignal(pending=t.state == "off"))
    if t.zero_since is not None and t.last_ts is not None and ts - t.last_ts > confirm_gap:
        t = replace(t, zero_since=None)
    if t.draw_last_ts is not None and ts - t.draw_last_ts > WINDOW_MAX_GAP_SECONDS:
        t = replace(t, **_NO_WINDOW)
    signal = GridSignal()
    grid_import = ongrid is not None and ongrid < GRID_CHARGE_W
    if offgrid >= threshold and mode != "no":
        t, signal = _draw(t, ts, offgrid, ongrid, wh, grid_import, mode)
    elif offgrid >= threshold:
        lost = t.state != "off"
        t = replace(t, state="off", off_since=t.off_since if t.state == "off" and t.off_since else ts,
                    on_since=None, zero_since=None, tripped=False, trip_w=None, trip_at=None, confirmed_by=None,
                    lost_by="backup_draw" if lost else t.lost_by)
        signal = GridSignal(lost=lost, lost_at=ts if lost else None)
    elif grid_import:
        t = replace(t, **_NO_WINDOW)
        was_off = t.state == "off"
        t = replace(t, state="on", off_since=None, on_since=ts if t.state != "on" else (t.on_since or ts),
                    zero_since=None, tripped=False, confirmed_by="grid_charging" if was_off else t.confirmed_by)
        signal = GridSignal(returned_at=ts if was_off else None)
    elif t.state == "on":
        if t.draw_since is not None and t.draw_last_ts is not None:
            pause = t.draw_pause_since if t.draw_pause_since is not None else ts
            if ts - pause > DRAW_PAUSE_MAX_SECONDS or wh is None:
                t = replace(t, zero_since=None, **_NO_WINDOW)
            elif wh > t.draw_start_wh + 0.5:  # bat_wh rose: the drop is judged from the new level
                t = replace(_start_window(t, ts, 0.0, wh), zero_since=None, draw_pause_since=pause)
            else:  # a load pause inside the window: integrate 0 W, keep the window (a fridge cycles)
                t = _integrate(t, ts, 0.0, zero_since=None, draw_pause_since=pause)
        elif t.zero_since is not None or t.bypass_active or t.draw_pts or t.draw_start_wh is not None:
            t = replace(t, zero_since=None, **_NO_WINDOW)
    else:
        t = replace(t, **_NO_WINDOW)
        trip_now = None
        last, prev = t.last_backup, t.prev_backup
        if t.state == "off" and t.failed_since_backup and not t.tripped and last is not None and (
                last >= TRIP_MIN_W or (last >= TRIP_RISE_MIN_W and prev is not None and last - prev >= TRIP_RISE_STEP_W)):
            trip_now = last
            t = replace(t, tripped=True, trip_w=last, trip_at=ts)
        zero_since = t.zero_since if t.zero_since is not None else ts
        if not t.tripped and ts - zero_since >= RETURN_CONFIRM_SECONDS:
            was_off = t.state == "off"
            back = zero_since if was_off else ts
            t = replace(t, state="on", off_since=None, on_since=back, zero_since=None,
                        confirmed_by="idle_5min" if was_off else None)
            signal = GridSignal(returned_at=back if was_off else None, trip_w=trip_now)
        else:
            t = replace(t, zero_since=zero_since)
            signal = GridSignal(trip_w=trip_now, pending=t.state == "off")
    t = replace(t, last_ts=ts, prev_backup=t.last_backup, last_backup=offgrid, failed_since_backup=False,
                wh_prev=wh_prev)
    return t, signal


_NO_WINDOW = {"draw_since": None, "draw_start_wh": None, "draw_wh": 0.0, "bypass_active": False, "draw_last_ts": None,
              "draw_last_w": None, "draw_pause_since": None, "draw_pts": ()}


def merge_resolution(res, delta, tol=RES_TOLERANCE_WH):
    """bat_wh resolution after observing one more |Δ| (Wh): ≈ GCD with ``tol`` slack, so 102.4 + 153.6 → 51.2 and
    51 / 52 (integer rounding of 51.2-Wh steps) → 51; ~5 Wh steps stay ~5. Same as Android GridHysteresis.mergeResolution."""
    d = _num(delta)
    if d is None or d <= 0.5:
        return res
    if res is None:
        return d
    a, b = max(res, d), min(res, d)
    while b > tol:
        r = math.fmod(a, b)
        if r <= tol or b - r <= tol:
            return b
        a, b = b, r
    return b


def quantum_of(t: GridTracker):
    """The SOC step (Wh) when the capacity is reported in whole SOC steps (learned resolution ≥ 20 Wh), else None."""
    res = t.wh_res
    return res if res is not None and res >= QUANTIZED_MIN_WH else None


def _limits(t: GridTracker):
    """(E for «no discharge», minimum drop for a loss, E after which an inconclusive window restarts)."""
    q = quantum_of(t)
    if q is None:
        return BYPASS_WINDOW_WH, DISCHARGE_MIN_WH, BYPASS_WINDOW_MAX_WH
    return (max(BYPASS_WINDOW_WH, QUANTIZED_FLAT_STEPS * q), max(DISCHARGE_MIN_WH, (QUANTIZED_LOSS_STEPS - 0.2) * q),
            max(BYPASS_WINDOW_MAX_WH, QUANTIZED_MAX_STEPS * q))


def _start_window(t: GridTracker, ts: float, w: float, wh: float) -> GridTracker:
    return replace(t, draw_since=ts, draw_start_wh=wh, draw_wh=0.0, draw_last_ts=ts, draw_last_w=w,
                   draw_pause_since=None, draw_pts=((ts, 0.0),))


def _integrate(t: GridTracker, ts: float, w: float, **extra) -> GridTracker:
    """Add the energy since the last window poll (trapezoid over any gap ≤ WINDOW_MAX_GAP_SECONDS)."""
    energy = t.draw_wh + ((t.draw_last_w or 0.0) + w) / 2.0 * max(0.0, ts - t.draw_last_ts) / 3600.0
    pts = (t.draw_pts + ((ts, energy),))[-WINDOW_POINTS:]
    return replace(t, draw_wh=energy, draw_last_ts=ts, draw_last_w=w, draw_pts=pts, **extra)


def _loss_start(t: GridTracker, drop: float, since: float) -> float:
    """Back-dating of a learned-bypass loss: the window start (fine resolution), or — quantized — the earliest window
    poll after which the backup output delivered ≤ D (Wh). The reported drop lags the cells by < 1 step while losses and
    the inverter's own draw make the cells fall faster than the backup output, so this lands within ~½ step of the real
    start at 200 W (sparse polls: within one poll interval); never before the window start."""
    q = quantum_of(t)
    if q is None or not t.draw_pts:
        return since
    budget = drop
    for ts, energy in t.draw_pts:
        if t.draw_wh - energy <= budget:
            return max(since, ts)
    return since


def _draw(t: GridTracker, ts: float, offgrid: float, ongrid, wh, grid_import: bool, mode: str):
    """The backup output draws (≥ threshold) and bypass handling is on (auto / yes): rules A and B, learned mode."""
    # energy window: E = ∫ backup W dt since draw_since, D = bat_wh drop since then; gaps ≤ 30 min are integrated
    export = ongrid is not None and ongrid > GRID_EXPORT_W
    if wh is None or export:
        t = replace(t, draw_since=None, draw_start_wh=None, draw_wh=0.0, draw_last_ts=None, draw_last_w=None,
                    draw_pause_since=None, draw_pts=())
    elif t.draw_since is None or t.draw_start_wh is None or t.draw_last_ts is None:
        t = _start_window(t, ts, offgrid, wh)
    elif wh > t.draw_start_wh + 0.5:
        t = _start_window(t, ts, offgrid, wh)  # bat_wh rose (a top-up ended): judge the drop from the new level
    else:
        t = _integrate(t, ts, offgrid, draw_pause_since=None)
    window = t.draw_since is not None and t.draw_start_wh is not None
    expected = t.draw_wh if window else 0.0
    drop = (t.draw_start_wh - wh) if window else 0.0
    flat_wh, loss_wh, max_wh = _limits(t)
    learned = t.bypass_load_seen or mode == "yes"
    since = t.draw_since if window else ts

    def restart(x):
        return _start_window(x, ts, offgrid, wh) if wh is not None and not export else x

    if grid_import or (window and expected >= flat_wh and drop < BYPASS_MAX_DROP_RATIO * expected):
        # A / B: the grid feeds the backup load (bypass) → light ON, learn it
        basis = "grid_charging" if grid_import else "bypass_no_discharge"
        was_off = t.state == "off"
        back = ts if grid_import else since
        t = replace(t, state="on", off_since=None, on_since=t.on_since if t.state == "on" and t.on_since else back,
                    zero_since=None, tripped=False, trip_w=None, trip_at=None,
                    confirmed_by=basis if t.state != "on" else t.confirmed_by,
                    bypass_load_seen=mode == "auto" or t.bypass_load_seen, bypass_active=True)
        return restart(t), GridSignal(returned_at=back if was_off else None)
    if window and drop >= loss_wh and drop >= DISCHARGE_MIN_RATIO * expected:
        # the battery pays for the load → a real outage (in learned mode: confirmed only now, back-dated)
        lost = t.state != "off"
        at = _loss_start(t, drop, since) if learned else ts
        t = replace(t, state="off", off_since=t.off_since if not lost and t.off_since else at, on_since=None,
                    zero_since=None, tripped=False, trip_w=None, trip_at=None, confirmed_by=None,
                    lost_by=("battery_discharge" if learned else "backup_draw") if lost else t.lost_by,
                    bypass_active=False)
        return restart(t), GridSignal(lost=lost, lost_at=at if lost else None)
    if window and expected >= max_wh:
        t = restart(t)  # inconclusive (partly from the battery?): judge a fresh window
    if learned and t.state != "off" and not t.bypass_active:
        # learned bypass: a new draw is not an outage until the battery visibly discharges — keep the state
        return replace(t, zero_since=None), GridSignal(pending_loss=True)
    if learned and t.bypass_active:
        return replace(t, zero_since=None), GridSignal()  # still the same grid-fed draw, re-judged per window
    # legacy rule: the backup output draws → no light, immediately
    lost = t.state != "off"
    t = replace(t, state="off", off_since=t.off_since if not lost and t.off_since else ts, on_since=None,
                zero_since=None, tripped=False, trip_w=None, trip_at=None, confirmed_by=None,
                lost_by="backup_draw" if lost else t.lost_by, bypass_active=False)
    return t, GridSignal(lost=lost, lost_at=ts if lost else None)


def _seed(tracker, bypass_seen):
    tracker = tracker or GridTracker()
    return replace(tracker, bypass_load_seen=True) if bypass_seen and not tracker.bypass_load_seen else tracker


def replay(rows, *, threshold_w=DEFAULT_THRESHOLD_W, confirm_gap=DEFAULT_CONFIRM_GAP_SECONDS, tracker=None,
           bypass="auto", bypass_seen=False):
    """Run :func:`step` over history rows ({ts, offgrid_w, ongrid_w, bat_wh}, any order) → final tracker.

    ``bypass_seen``: the persisted learned flag of this device (ignored with ``bypass="no"``)."""
    mode = normalize_bypass_mode(bypass)
    tracker = _seed(tracker, bypass_seen and mode != "no")
    for row in sorted((r for r in rows if r.get("ts") is not None), key=lambda r: r["ts"]):
        tracker, _ = step(tracker, row["ts"], row.get("offgrid_w"), row.get("ongrid_w"), row.get("bat_wh"),
                          threshold_w=threshold_w, confirm_gap=confirm_gap, bypass=mode)
    return tracker


def light_states(rows, *, threshold_w=DEFAULT_THRESHOLD_W, confirm_gap=DEFAULT_CONFIRM_GAP_SECONDS, bypass="auto",
                 bypass_seen=False, now=None):
    """[(ts, state)] per stored poll (sorted, ``ts`` ≤ ``now``) after back-dating — the states :func:`timeline` draws.

    A light return confirmed by 5 min without load (or by «no discharge» in bypass) is back-dated to the start of that
    run, a loss confirmed by battery discharge in the learned bypass mode to the start of its window."""
    mode = normalize_bypass_mode(bypass)
    points = sorted((r for r in rows if r.get("ts") is not None and (now is None or r["ts"] <= now)),
                    key=lambda r: r["ts"])
    states, tracker = [], _seed(None, bypass_seen and mode != "no")
    for row in points:
        tracker, signal = step(tracker, row["ts"], row.get("offgrid_w"), row.get("ongrid_w"), row.get("bat_wh"),
                               threshold_w=threshold_w, confirm_gap=confirm_gap, bypass=mode)
        back_to, back_state = ((signal.returned_at, "on") if signal.returned_at is not None
                               else (signal.lost_at, "off") if signal.lost and signal.lost_at is not None
                               else (None, None))
        if back_to is not None:
            for i in range(len(states) - 1, -1, -1):  # back-date to the start of the confirming run / window
                if states[i][0] < back_to:
                    break
                states[i] = (states[i][0], back_state)
        states.append((row["ts"], tracker.state or "unknown"))
    return states


def timeline(rows, *, start, now, threshold_w=DEFAULT_THRESHOLD_W, confirm_gap=DEFAULT_CONFIRM_GAP_SECONDS,
             max_gap=300.0, bypass="auto", bypass_seen=False, states=None):
    """Merged [{start, end, state}] (epoch seconds) over [start, now]: state on / off / unknown.

    Each span between two consecutive polls ≤ ``max_gap`` apart takes the confirmed state after the earlier poll
    (a single failed poll keeps the last confirmed state), back-dated as in :func:`light_states` (pass ``states``
    to reuse them). Longer gaps, time before the first poll and an unconfirmed state are ``unknown``. The last poll
    extends to ``now`` only when it is ≤ ``max_gap`` old.
    """
    if states is None:
        states = light_states(rows, threshold_w=threshold_w, confirm_gap=confirm_gap, bypass=bypass,
                              bypass_seen=bypass_seen, now=now)
    else:
        states = [st for st in states if st[0] <= now]
    spans = []
    for i, (t0, state) in enumerate(states):
        t1 = states[i + 1][0] if i + 1 < len(states) else now
        if t1 - t0 > max_gap:
            spans.append((t0, t0, state))  # zero-length: the gap is unknown
            continue
        spans.append((t0, t1, state))
    merged = []
    cursor = start
    for t0, t1, state in spans:
        a, b = max(t0, start), min(t1, now)
        if b <= a:
            continue
        if a > cursor:
            _push(merged, cursor, a, "unknown")
        _push(merged, a, b, state)
        cursor = b
    if now > cursor:
        _push(merged, cursor, now, "unknown")
    return [{"start": a, "end": b, "state": s} for a, b, s in merged]


# ---- Backup draw that is grid pass-through, not battery output (the battery flow and the day statistics) ----

def light_passthrough(state, offgrid_w, *, threshold_w=DEFAULT_THRESHOLD_W, bypass="auto", discharging=False) -> bool:
    """The backup output draws while the light tracker says ON → the draw is UPS pass-through from the grid.

    Same decision as the light shown to the user: with bypass handling on (auto / yes) a draw keeps the light ON
    only when the tracker attributes it to the grid — confirmed (``bypass_active``) or, once bypass is learned /
    forced, as a *pending loss* until the battery visibly discharges (then OFF, and the draw is battery output).
    ``bypass="no"``: a draw always means OFF, so never pass-through here (grid charging is handled by the AC rule).
    ``discharging``: the bat_capacity trend says the battery is falling (≥ 2 SOC steps in 30 min / the regression) —
    then the battery pays for the draw and it is NOT pass-through, whatever the light says (field report: «Світло є» +
    «З мережі 204 Вт» while the battery fed the backup in a real outage).
    Venus E 3.0 field report: SOC 100 %, grid present, backup 1.59 kW, ongrid 0 — light «є» but «Розряджається
    1,6 кВт», because ``bypass_active`` was cleared by every poll gap > confirm_gap (15-min background polls) and is
    false for the first ≥ 30 Wh of every new window. Same rules as Android GridHysteresis.lightPassthrough."""
    off = _num(offgrid_w)
    return (state == "on" and off is not None and off >= float(threshold_w) and not discharging
            and normalize_bypass_mode(bypass) != "no")


def capacity_resolution(rows):
    """Learned bat_wh resolution of stored rows (sorted by ts) — :func:`merge_resolution` over consecutive steps."""
    res, prev = None, None
    for row in rows:
        wh = _num(row.get("bat_wh"))
        if wh is None:
            continue
        if prev is not None and abs(wh - prev) > 0.5:
            res = merge_resolution(res, abs(wh - prev))
        prev = wh
    return res


FALLING_WINDOW_SECONDS = 1800.0     # capacity trend window (server BATTERY_TREND_WINDOW_SECONDS / Android TREND_WINDOW)


def capacity_falling_marks(rows):
    """Per row (sorted by ts): True = bat_wh fell by ≥ 2 SOC steps within the previous 30 min (whole-step units only,
    learned resolution ≥ 20 Wh) — the battery pays for the backup draw, so it is not pass-through (stats side of the
    live trend guard; one step is the standby top-up dip). Fine-resolution units: all False (their stored flow says
    it). Same rules as Android GridHysteresis.capacityFallingMarks."""
    out = [False] * len(rows)
    res = capacity_resolution(rows)
    if res is None or res < QUANTIZED_MIN_WH:
        return out
    need = (QUANTIZED_LOSS_STEPS - 0.2) * res
    window = []   # deque of (ts, wh) with decreasing wh (sliding max)
    head = 0
    for i, row in enumerate(rows):
        ts, wh = _num(row.get("ts")), _num(row.get("bat_wh"))
        if ts is None or wh is None:
            continue
        while head < len(window) and ts - window[head][0] > FALLING_WINDOW_SECONDS:
            head += 1
        while len(window) > head and window[-1][1] <= wh:
            window.pop()
        window.append((ts, wh))
        out[i] = window[head][1] - wh >= need
    return out


CAPACITY_FLAT_QUANTA = 2.0          # a real discharge of this many SOC steps (rated/100 each) must show in bat_wh
CAPACITY_FLAT_MIN_W = 50.0          # backup draw that counts for the guard (above noise / standby)
CAPACITY_FLAT_MAX_GAP_SECONDS = 1200.0  # polls further apart break the run (phone background polls ≈ 15 min)
CAPACITY_FLAT_EXPORT_W = 10.0       # ongrid above this = the battery also feeds the grid side: the guard does not judge


def soc_quantum(rated_wh=None, rows=None):
    """Wh of one SOC step: rated/100, else the median bat_wh / soc of stored rows (soc ≥ 20 %), else None."""
    rated = _num(rated_wh)
    if rated is not None and rated > 0:
        return rated / 100.0
    ratios = sorted(wh / soc for r in rows or ()
                    if (soc := _num(r.get("soc"))) is not None and soc >= 20 and (wh := _num(r.get("bat_wh"))) is not None
                    and wh > 0)
    if not ratios:
        return None
    mid = len(ratios) // 2
    return ratios[mid] if len(ratios) % 2 else (ratios[mid - 1] + ratios[mid]) / 2.0


def capacity_flat_marks(rows, quantum, *, min_w=CAPACITY_FLAT_MIN_W, max_gap=CAPACITY_FLAT_MAX_GAP_SECONDS,
                        quanta=CAPACITY_FLAT_QUANTA):
    """Per row (``rows`` sorted by ts): True = the backup draw is pass-through because the battery did not pay for it.

    Over the shortest run of consecutive polls ending at the row where every poll draws ≥ ``min_w`` on the backup
    output (bat_wh known, not exporting to the grid side, gaps ≤ ``max_gap``) and the expected energy E = ∫backup W
    dt reaches ``quanta`` SOC steps, a real discharge would have lowered bat_wh by ≥ one step (it is reported in
    whole steps at worst, conversion losses only add). If bat_wh stayed flat or rose (end ≥ start − ½ step) the load
    came from the grid. Too short a run → False (unchanged). Same rules as Android GridHysteresis.capacityFlatMarks."""
    out = [False] * len(rows)
    q = _num(quantum)
    if q is None or q <= 0:
        return out
    need = quanta * q
    cum = [0.0] * len(rows)
    run = start = None   # run: first index of the current qualifying run; start: window start (largest valid)
    prev = None
    for i, row in enumerate(rows):
        off, on, wh, ts = _num(row.get("offgrid_w")), _num(row.get("ongrid_w")), _num(row.get("bat_wh")), _num(row.get("ts"))
        if ts is None or off is None or off < min_w or wh is None or (on is not None and on > CAPACITY_FLAT_EXPORT_W):
            run = start = prev = None
            continue
        if run is None or not 0 < ts - prev[0] <= max_gap:
            run, start, cum[i] = i, None, 0.0
        else:
            cum[i] = cum[i - 1] + (prev[1] + off) / 2.0 * (ts - prev[0]) / 3600.0
        prev = (ts, off)
        if start is None and cum[i] - cum[run] >= need:
            start = run
        if start is not None:
            while start + 1 < i and cum[i] - cum[start + 1] >= need:
                start += 1
            out[i] = wh >= _num(rows[start].get("bat_wh")) - 0.5 * q
    return out


def capacity_flat_now(rows, quantum, **kwargs) -> bool:
    """:func:`capacity_flat_marks` for the newest row (live poll; ``rows`` = recent polls incl. the current one)."""
    ordered = sorted((r for r in rows if r.get("ts") is not None), key=lambda r: r["ts"])
    return bool(ordered) and capacity_flat_marks(ordered, quantum, **kwargs)[-1]


def passthrough_marks(rows, *, threshold_w=DEFAULT_THRESHOLD_W, confirm_gap=DEFAULT_CONFIRM_GAP_SECONDS,
                      bypass="auto", bypass_seen=False, rated_wh=None, states=None):
    """{ts} of stored polls whose backup draw was grid pass-through: :func:`light_passthrough` on the back-dated light
    state (a loss later confirmed by battery discharge is not pass-through; nor a row whose capacity was falling,
    :func:`capacity_falling_marks`) or :func:`capacity_flat_marks`."""
    ordered = sorted((r for r in rows if r.get("ts") is not None), key=lambda r: r["ts"])
    if states is None:
        states = light_states(ordered, threshold_w=threshold_w, confirm_gap=confirm_gap, bypass=bypass,
                              bypass_seen=bypass_seen)
    state_at = dict(states)
    flat = capacity_flat_marks(ordered, soc_quantum(rated_wh, ordered))
    falling = capacity_falling_marks(ordered)
    return {r["ts"] for r, f, down in zip(ordered, flat, falling)
            if f or light_passthrough(state_at.get(r["ts"]), r.get("offgrid_w"), threshold_w=threshold_w,
                                      bypass=bypass, discharging=down)}


def _push(merged, a, b, state):
    if b <= a:
        return
    if merged and merged[-1][2] == state and abs(merged[-1][1] - a) < 1e-6:
        merged[-1][1] = b
    else:
        merged.append([a, b, state])
