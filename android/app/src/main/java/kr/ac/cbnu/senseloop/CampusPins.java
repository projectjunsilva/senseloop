package kr.ac.cbnu.senseloop;

import java.util.ArrayList;
import java.util.List;

import kr.ac.cbnu.senseloop.UiIntegrationContract.MissionItem;

/** Screen-space marker grouping, independent of map projection and device density. */
final class CampusPins {
    private CampusPins() {}

    static final class Group {
        final List<MissionItem> items = new ArrayList<>();
        double x;
        double y;

        Group(MissionItem item, double x, double y) {
            items.add(item);
            this.x = x;
            this.y = y;
        }

        private void merge(Group other) {
            double weight = (double) other.items.size() / (items.size() + other.items.size());
            x += (other.x - x) * weight;
            y += (other.y - y) * weight;
            items.addAll(other.items);
        }
    }

    // At most 34 sensors. Recheck centres after each merge to avoid chains across campus.
    static void combineOverlaps(List<Group> groups, int spacing) {
        while (groups.size() > 1) {
            double closest = spacing;
            int first = -1;
            int second = -1;
            for (int i = 0; i < groups.size(); i++) {
                Group a = groups.get(i);
                for (int j = i + 1; j < groups.size(); j++) {
                    Group b = groups.get(j);
                    double distance = Math.hypot(a.x - b.x, a.y - b.y);
                    if (distance < closest) {
                        closest = distance;
                        first = i;
                        second = j;
                    }
                }
            }
            if (first < 0) break;
            groups.get(first).merge(groups.remove(second));
        }
    }

    static boolean recommended(MissionItem item) {
        return "RECOMMENDED".equals(item.participationMode) && UiMissionPolicy.canSelect(item);
    }

    static long remainingMs(MissionItem item, long receivedAt, long now) {
        return Math.max(0, item.cooldownRemainingMs - Math.max(0, now - receivedAt));
    }
}
