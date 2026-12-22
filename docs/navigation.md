# Navigation: setup and limits

WS-20 (AVN-182). For the person who prepares and runs a walking route. Design: `docs/architecture.md` WS-20. Demo: scenario 7 in `docs/demo-script.md`.

**Navigation says where the next turn is. It does not say that a road, crossing or path is safe.** It knows nothing about traffic, traffic lights, steps, roadworks or obstacles. The user keeps using a cane, guide dog or guide as usual, and on every test walk a safety lead walks beside them.

## How it works

1. The user says "take me to `<place>`". The phone gets a good GPS fix.
2. The phone asks our backend `GET /route`, and the backend asks Google Maps for a walking route. The Maps key stays on the backend.
3. The phone holds the whole route and follows it by GPS, speaking each step through the priority engine, so a hazard warning can always cut in.
4. Within 15 m of a step's end, the next step is spoken and the phone vibrates.
5. More than 50 m from the route, the phone asks for a new route, once per trip.
6. "Stop navigation" is recognised by the voice router. Connecting it to the navigation module is part of the voice wiring task.

## Prepare a route

Do this the day before, and again on the day.

1. Choose an outdoor route of 5 to 10 minutes with open sky, wide pavements and no unmarked road crossing. Avoid narrow streets between tall buildings.
2. Backend: set `MOCK_MODE=false`, `MAPS_API_KEY` and `APP_API_KEY_HASHES` (see `.env.example`). In mock mode every request returns the same stored test route.
3. Phone: build with `location` in `REAL_SEAMS`, then allow precise location. Without that seam, the app replays a stored walk instead of using GPS.
4. Stand at the start for a minute with the app open, so GPS settles.
5. Ask for the destination. Check that the place it found is the one you meant: "nearest pharmacy" can change with opening hours or a small move of the start point.
6. Walk it with a sighted teammate. Note every turn that is spoken too early, too late or not at all, and every place where GPS drops out.
7. Change the start or the destination if a turn is unreliable. Do not plan to talk over it.
8. If you record the walk as a GPX file for desk replay, keep it out of Git: field recordings are never committed.

The formal field check is WS20-11 (AVN-181): record it with `docs/templates/test-report-template.md`. It has not been done yet, so the numbers in this page are starting values.

## Practise at a desk

Without the `location` seam the app replays `tests/fixtures/routes/pharmacy_walk.gpx`. It is also the demo's fallback when there is no GPS. The automated tests use the same file.

## GPS limits

| Situation | What happens | What the user hears |
| --- | --- | --- |
| Open sky | Usually within 5 to 10 m | Normal steps |
| Between tall buildings, under trees or bridges | The position can jump by tens of metres, even to the wrong side of the street | A step may come early or late |
| Indoors, metro, underpass | No usable position. There is no indoor navigation. | "No GPS. I can't tell where you are right now..." once, then "GPS is back." |
| Location permission off | Navigation does not start | "I can't use your location. Please allow location for this app in settings." |
| Standing still | Position is checked less often, to save battery. It returns to about once a second after a few metres. | Nothing |

- Positions with an error radius above 30 m are ignored, because a wrong turn instruction is worse than a late one.
- GPS cannot tell which way the user is facing while they stand still, or which side of the street they are on.
- The limits above are in `android/app/src/main/resources/config/gps.json`. The 15 m and 50 m radii are in `RouteTracker.kt`.

## Without a network, and route caching

- **During a walk:** the route is already on the phone, so steps continue with no network. Only a new route after leaving the path needs the network; if that fails, the phone keeps the old route.
- **Starting a walk:** needs the network. The phone does not save routes between trips.
- **On the backend:** a route is reused for 10 minutes for the same destination from about the same place (roughly 100 m). If Maps fails, the last good route is used for up to 6 hours. It is kept in memory only, so restarting the backend clears it. Ask for the demo route once shortly before the demo, and do not restart the backend after that.
- With no route at all, navigation does not start. The backend's message is "I can't get directions right now."

## Privacy

The start position and destination go only to our backend, which sends them to Google Maps. Coordinates are never written to a log.

## Known limits

- One new route per trip. After a second wrong turn the phone keeps following the last route.
- Walking only: no public transport, no driving.
- The vibration is one pulse, the same for left and right turns.
- Steps are spoken in the words Google Maps sends.
- Never tested on a phone or on a street yet.
