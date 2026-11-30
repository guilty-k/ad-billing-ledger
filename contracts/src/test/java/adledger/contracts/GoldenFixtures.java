package adledger.contracts;

import adledger.contracts.events.v1.ClickEvent;
import adledger.contracts.events.v1.ImpressionEvent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 골든 픽스처(그 시점 스키마로 직렬화한 바이트)를 만든다.
 * 계약을 바꾸기 직전에 `./gradlew :contracts:freezeContract -Pname=NNNN-설명`으로 한 번 실행해
 * "그때의 프로듀서가 보낸 바이트"를 남긴다. 이미 있는 픽스처는 덮어쓰지 않는다.
 */
public final class GoldenFixtures {

    public static ClickEvent sampleClick() {
        return ClickEvent.newBuilder()
                .setEventId("clk_0f8fad5b-d9cb-469f-a165-70867728950e")
                .setImpressionId("0f8fad5b-d9cb-469f-a165-70867728950e")
                .setCampaignId(1001)
                .setAdvertiserId(77)
                .setUserId("user-42")
                .setPriceKrw(350)
                .setOccurredAtMs(1_795_000_000_000L)
                .setPlacementId("search-top")
                .setDeviceType("mobile")
                .build();
    }

    public static ImpressionEvent sampleImpression() {
        return ImpressionEvent.newBuilder()
                .setImpressionId("0f8fad5b-d9cb-469f-a165-70867728950e")
                .setCampaignId(1001)
                .setAdvertiserId(77)
                .setUserId("user-42")
                .setPlacementId("search-top")
                .setPriceKrw(350)
                .setOccurredAtMs(1_795_000_000_000L)
                .build();
    }

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args[0]);
        String name = args[1];
        Files.createDirectories(dir);
        write(dir.resolve(name + ".click_event.binpb"), sampleClick().toByteArray());
        write(dir.resolve(name + ".impression_event.binpb"), sampleImpression().toByteArray());
    }

    private static void write(Path path, byte[] bytes) throws IOException {
        if (Files.exists(path)) {
            throw new IllegalStateException("이미 고정된 픽스처는 덮어쓰지 않는다: " + path);
        }
        Files.write(path, bytes);
    }

    private GoldenFixtures() {
    }
}
