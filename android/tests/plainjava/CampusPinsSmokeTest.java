package kr.ac.cbnu.senseloop;

import java.util.ArrayList;
import java.util.List;

import kr.ac.cbnu.senseloop.UiIntegrationContract.MissionItem;

public final class CampusPinsSmokeTest {
    public static void main(String[] args) {
        MissionItem ready = new MissionItem("sensor 07", "도서관", "RECOMMENDED", null, 100, true, 0);
        MissionItem waiting = new MissionItem("sensor 15", "사회과학대", "RECOMMENDED",
                "MISSION_COOLDOWN", 100, false, 1_800_000);
        MissionItem manual = new MissionItem("sensor 32", "테니스장", "MANUAL_ONLY", null, null, true, 0);
        if (!CampusPins.recommended(ready) || CampusPins.recommended(waiting) || CampusPins.recommended(manual)) {
            throw new AssertionError("Only available recommendations have an egg");
        }
        if (CampusPins.remainingMs(waiting, 100, 1_800_099) != 1
                || CampusPins.remainingMs(waiting, 100, 1_800_150) != 0 || UiMissionPolicy.canSelect(waiting)) {
            throw new AssertionError("Elapsed time alone cannot enable a mission");
        }
        for (int scale : new int[]{1, 4}) {
            List<CampusPins.Group> groups = new ArrayList<>();
            groups.add(new CampusPins.Group(ready, 0, 0));
            groups.add(new CampusPins.Group(waiting, 0, 0));
            groups.add(new CampusPins.Group(manual, 20 * scale, 0));
            CampusPins.combineOverlaps(groups, 40);
            if (groups.size() != (scale == 1 ? 1 : 2)
                    || !groups.get(0).items.containsAll(List.of(ready, waiting))
                    || groups.stream().mapToInt(group -> group.items.size()).sum() != 3) {
                throw new AssertionError("All locations must stay reachable at each zoom level");
            }
        }
        System.out.println("PASS: campus marker grouping, recommendation and cooldown");
    }
}
