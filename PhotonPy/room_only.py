#!/usr/bin/env python3
"""room_only.py - create a Hypper/Photon room with a custom (rich-text) name.

Extracted from hypper_tv.py: only the room-creation part, no monitor wall and
no video. Keeps the room alive until --seconds elapses or Ctrl+C.

Usage:
    python room_only.py --room "My room" --password 1234 --seconds 600
    python room_only.py --room "<color=red>HypperTV</color>" --raw-name
"""
import argparse
import asyncio
import os
import sys
import time

try:
    sys.stdout.reconfigure(encoding='utf-8', errors='replace')
    sys.stderr.reconfigure(encoding='utf-8', errors='replace')
except Exception:
    pass

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hypper_tv as _tv  # noqa: F401  (loads packed photon0509 / ptWorkFreeze)
import ptWorkFreeze as pt


def _patch_reliable_receive() -> None:
    """Pump + retransmit unacked UDP fragments while waiting for a reply.

    Photon splits room names > ~1.1 KB into FRAGMENT commands. The packed client
    sends them once and never calls retransmit() inside receive_timeout(), so a
    single lost datagram makes a long-name CreateGame fail with
    "no game server address". Slice the wait into 300 ms pumps and retransmit.
    """
    import photon0509 as _ph
    cls = _ph.AsyncPhotonUdp
    if getattr(cls, '_hypper_reliable_patch', False):
        return

    async def receive_timeout(self, ms: int):
        if self._queue:
            return self._queue.popleft()
        deadline = time.monotonic() + max(0.0, ms / 1000.0)
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return (255, b"")
            step = min(remaining, 0.30)
            msgs = await asyncio.to_thread(self._c.pump, max(0.01, step))
            self._queue.extend(msgs)
            try:
                await asyncio.to_thread(self._c.retransmit, 0.30, 40)
            except Exception:
                pass
            if self._queue:
                return self._queue.popleft()

    cls.receive_timeout = receive_timeout
    cls._hypper_reliable_patch = True


async def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--room", default="", help="room name (raw rich text with --raw-name)")
    ap.add_argument("--room-file", default="", help="read the room name from a UTF-8 file")
    ap.add_argument("--raw-name", action="store_true", default=True,
                    help="keep rich-text tags in the room name (default)")
    ap.add_argument("--password", default="")
    ap.add_argument("--max", type=int, default=10)
    ap.add_argument("--mode", type=int, default=0, choices=[0, 1, 2])
    ap.add_argument("--max-props", type=int, default=1000)
    ap.add_argument("--max-vehicles", type=int, default=40)
    ap.add_argument("--pvp", action="store_true", default=False)
    ap.add_argument("--hidden", action="store_true", help="do not show in lobby")
    ap.add_argument("--closed", action="store_true", help="close room for new players")
    ap.add_argument("--nick", default="RoomOnly")
    ap.add_argument("--app-ver", default="0.5.1.1",
                    help="Photon AppVersion (game 0.5.1.1; hypper-tv default was 0.5.0.9)")
    ap.add_argument("--seconds", type=float, default=0.0, help="0 = keep alive until Ctrl+C")
    args = ap.parse_args()

    # Photon separates lobby rooms by AppVersion; the game is 0.5.1.1 while the
    # packed hypper-tv module still says 0.5.0.9.
    pt.PHOTON_APP_VER = args.app_ver
    try:
        import photon0509 as _ph
        _ph.APP_VER = args.app_ver
    except Exception:
        pass

    name = args.room
    if args.room_file:
        with open(args.room_file, 'r', encoding='utf-8') as f:
            name = f.read()
    _patch_reliable_receive()
    if not name:
        print("no room name given", flush=True)
        return 1
    print(f"room: {name!r} (len={len(name)})", flush=True)

    st = pt.make_state("roomonly")
    st["custom_id"] = pt.default_uid() if hasattr(pt, "default_uid") else st["custom_id"]
    st["playfab_id"] = st["custom_id"]
    st["nickname"] = args.nick

    if not await pt.connect_to_name_server(st):
        print("connect failed", flush=True)
        return 1
    if not await pt.create_room(
        st, name, max_players=args.max, password=args.password, pvp=args.pvp,
        visible=not args.hidden, open_room=not args.closed, gamemode=args.mode,
        max_props=args.max_props, max_vehicles=args.max_vehicles,
    ):
        return 2

    print("room created; keeping alive", flush=True)
    ws = st["master_ws"]
    end = time.time() + args.seconds if args.seconds > 0 else None
    last_ping = time.time()
    try:
        while end is None or time.time() < end:
            msg_type, data = await ws.receive_timeout(500)
            if data:
                if msg_type == 4 and data[0] == 255:
                    ev = pt.parse_event_data(data)
                    params = ev.get("params", {})
                    actor = params.get(254)
                    nick = params.get(255)
                    print(f"[{time.strftime('%H:%M:%S')}] join actor={actor} nick={nick!r}", flush=True)
                elif msg_type == 4 and data[0] == 254:
                    print(f"[{time.strftime('%H:%M:%S')}] leave event", flush=True)
            for _mt, _dt in await ws.drain_acks():
                pass
            await ws.retransmit()
            if time.time() - last_ping > 3.0:
                try:
                    await ws.send_ping()
                except Exception:
                    pass
                last_ping = time.time()
    except (KeyboardInterrupt, asyncio.CancelledError):
        pass
    print("leaving room", flush=True)
    try:
        await ws.send_operation(pt.build_op(228))
        await asyncio.sleep(0.3)
    except Exception:
        pass
    try:
        await ws.aclose()
    except Exception:
        pass
    return 0


if __name__ == "__main__":
    try:
        sys.exit(asyncio.run(main()))
    except KeyboardInterrupt:
        sys.exit(0)
