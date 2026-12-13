package kr.ac.cbnu.senseloop;

import java.text.NumberFormat;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.StringJoiner;

import kr.ac.cbnu.senseloop.UiIntegrationContract.MissionItem;
import kr.ac.cbnu.senseloop.UiIntegrationContract.RewardSummary;

/** Display server responses without calculating eligibility, grants or cooldowns. */
public final class GamePresentation {
    private GamePresentation() { }

    private static final DateTimeFormatter KST = DateTimeFormatter
            .ofPattern("MM/dd HH:mm:ss", Locale.KOREA).withZone(ZoneId.of("Asia/Seoul"));

    public static String formatCoins(long units) {
        NumberFormat format = NumberFormat.getNumberInstance(Locale.KOREA);
        format.setMaximumFractionDigits(5);
        return format.format(CoinFormat.coinsFromUnits(units));
    }

    public static String formatWholeCoinBalance(long units) {
        return NumberFormat.getIntegerInstance(Locale.KOREA).format(units / CoinFormat.UNITS_PER_COIN);
    }

    public static String missionLabel(MissionItem item) {
        String sensor = item.sensorId == null ? "" : item.sensorId.replaceFirst("^sensor ", "센서 ");
        return item.recommendationScore == null ? sensor : sensor + " · 추천 " + item.recommendationScore + "점";
    }

    public static String serverTime(String timestamp) {
        if (timestamp == null) return null;
        try {
            return KST.format(OffsetDateTime.parse(timestamp));
        } catch (DateTimeException invalid) {
            return null;
        }
    }

    public static Long confirmedBalance(RewardSummary reward) {
        return reward.balanceConfirmed ? reward.committedBalanceUnits : null;
    }

    public static String elementLabel(String element) {
        return switch (String.valueOf(element)) {
            case "FIRE" -> "불";
            case "ICE" -> "얼음";
            case "EARTH" -> "땅";
            case "GHOST" -> "고스트";
            default -> "속성 미확인";
        };
    }

    public static String rewardDetails(RewardSummary reward) {
        String grade = switch (String.valueOf(reward.grade)) {
            case "NORMAL" -> "일반";
            case "EPIC" -> "에픽";
            case "LEGEND" -> "레전드";
            default -> "등급 미확인";
        };
        StringJoiner lines = new StringJoiner("\n").add(grade + " · " + elementLabel(reward.element));
        StringJoiner grants = new StringJoiner("  ·  ").setEmptyValue("추가 보너스 없음");
        if (reward.collectionBonusUnits > 0) grants.add("수집 성공 +" + formatCoins(reward.collectionBonusUnits));
        if (reward.fieldGapBonusUnits > 0) grants.add("공백 해소 +" + formatCoins(reward.fieldGapBonusUnits));
        lines.add(grants.toString());
        String completed = serverTime(reward.completedAt);
        String cooldown = serverTime(reward.cooldownUntil);
        if (completed != null) lines.add("보상 확정  " + completed);
        if (cooldown != null) lines.add("이 센서 재도전  " + cooldown);
        return lines.toString();
    }
}
