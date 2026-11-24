package adledger.contracts;

import adledger.contracts.campaign.v1.Campaign;
import adledger.contracts.collector.v1.ClickToken;
import adledger.contracts.events.v1.ClickEvent;
import adledger.contracts.events.v1.ImpressionEvent;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 계약 호환성 관문. 고정해 둔 모든 기준선에 대해 검사한다(전이적 호환).
 *
 * - 스키마 규칙: 기준선에 있던 필드·enum·RPC가 같은 번호·타입으로 남아 있는가
 * - 뒤 호환(backward): 옛 프로듀서가 보낸 바이트를 현재 코드가 읽는가
 * - 앞 호환(forward): 현재 코드가 보낸 바이트를 옛 스키마의 컨슈머가 읽는가
 */
class ContractCompatibilityTest {

    /** 계약에 포함된 현재 proto 파일. 새 파일을 추가하면 여기에도 넣는다. */
    private static final List<FileDescriptor> CURRENT = List.of(
            ClickEvent.getDescriptor().getFile(),
            ImpressionEvent.getDescriptor().getFile(),
            Campaign.getDescriptor().getFile(),
            ClickToken.getDescriptor().getFile());

    static Stream<String> baselines() throws IOException, URISyntaxException {
        Path dir = Path.of(ContractCompatibilityTest.class.getResource("/baseline").toURI());
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".desc"))
                    .map(n -> n.substring(0, n.length() - ".desc".length()))
                    .sorted()
                    .toList()
                    .stream();
        }
    }

    @ParameterizedTest
    @MethodSource("baselines")
    void 기준선_이후로_깨지는_스키마_변경이_없다(String baseline) throws Exception {
        List<String> violations = BreakingChangeDetector.violations(load(baseline).getFileList(), currentProtos());

        assertThat(violations).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("baselines")
    void 옛_프로듀서가_보낸_클릭을_현재_코드가_읽는다(String baseline) throws Exception {
        ClickEvent decoded = ClickEvent.parseFrom(golden(baseline + ".click_event.binpb"));

        assertThat(decoded.getEventId()).isEqualTo("clk_0f8fad5b-d9cb-469f-a165-70867728950e");
        assertThat(decoded.getImpressionId()).isEqualTo("0f8fad5b-d9cb-469f-a165-70867728950e");
        assertThat(decoded.getCampaignId()).isEqualTo(1001);
        assertThat(decoded.getAdvertiserId()).isEqualTo(77);
        assertThat(decoded.getUserId()).isEqualTo("user-42");
        assertThat(decoded.getPriceKrw()).isEqualTo(350);
        assertThat(decoded.getOccurredAtMs()).isEqualTo(1_795_000_000_000L);
        assertThat(decoded.getPlacementId()).isEqualTo("search-top");
    }

    @ParameterizedTest
    @MethodSource("baselines")
    void 옛_프로듀서가_보낸_노출을_현재_코드가_읽는다(String baseline) throws Exception {
        ImpressionEvent decoded = ImpressionEvent.parseFrom(golden(baseline + ".impression_event.binpb"));

        assertThat(decoded.getImpressionId()).isEqualTo("0f8fad5b-d9cb-469f-a165-70867728950e");
        assertThat(decoded.getCampaignId()).isEqualTo(1001);
        assertThat(decoded.getPriceKrw()).isEqualTo(350);
    }

    @ParameterizedTest
    @MethodSource("baselines")
    void 현재_코드가_보낸_이벤트를_옛_스키마_컨슈머가_읽는다(String baseline) throws Exception {
        Map<String, Descriptor> old = descriptors(load(baseline));
        for (Message current : List.<Message>of(GoldenFixtures.sampleClick(), GoldenFixtures.sampleImpression())) {
            Descriptor oldDescriptor = old.get(current.getDescriptorForType().getFullName());

            DynamicMessage seenByOldConsumer = DynamicMessage.parseFrom(oldDescriptor, current.toByteArray());

            for (FieldDescriptor oldField : oldDescriptor.getFields()) {
                FieldDescriptor currentField = current.getDescriptorForType().findFieldByNumber(oldField.getNumber());
                assertThat(seenByOldConsumer.getField(oldField))
                        .as("%s.%s", oldDescriptor.getFullName(), oldField.getName())
                        .isEqualTo(current.getField(currentField));
            }
            // 옛 컨슈머가 모르는 필드는 버려지지 않는다. 옛 코드가 DLT 등으로 다시 내보내도 원본이 보존된다.
            assertThat(current.getParserForType().parseFrom(seenByOldConsumer.toByteArray())).isEqualTo(current);
        }
    }

    @Test
    void 검사기는_깨지는_변경을_잡아낸다() throws Exception {
        List<FileDescriptorProto> baseline = load("0001-initial").getFileList();

        assertThat(BreakingChangeDetector.violations(baseline, mutateClickEvent(baseline, message ->
                message.removeField(indexOf(message, "price_krw")))))
                .containsExactly("필드 삭제: adledger.events.v1.ClickEvent.price_krw(#6)");

        assertThat(BreakingChangeDetector.violations(baseline, mutateClickEvent(baseline, message -> {
            int i = indexOf(message, "campaign_id");
            message.setField(i, message.getField(i).toBuilder().setType(FieldDescriptorProto.Type.TYPE_STRING));
        }))).containsExactly("필드 타입 변경: adledger.events.v1.ClickEvent.campaign_id(#3) TYPE_INT64 → TYPE_STRING");

        assertThat(BreakingChangeDetector.violations(baseline, mutateClickEvent(baseline, message -> {
            int i = indexOf(message, "user_id");
            message.setField(i, message.getField(i).toBuilder().setNumber(15));
        }))).containsExactly("필드 삭제: adledger.events.v1.ClickEvent.user_id(#5)");

        // 필드 추가는 허용한다.
        assertThat(BreakingChangeDetector.violations(baseline, mutateClickEvent(baseline, message ->
                message.addField(FieldDescriptorProto.newBuilder()
                        .setName("device_type").setNumber(9)
                        .setType(FieldDescriptorProto.Type.TYPE_STRING)
                        .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)))))
                .isEmpty();
    }

    private interface Mutation {
        void apply(DescriptorProto.Builder message);
    }

    private static List<FileDescriptorProto> mutateClickEvent(List<FileDescriptorProto> files, Mutation mutation) {
        List<FileDescriptorProto> out = new ArrayList<>();
        for (FileDescriptorProto file : files) {
            FileDescriptorProto.Builder builder = file.toBuilder();
            for (int i = 0; i < builder.getMessageTypeCount(); i++) {
                if (file.getPackage().equals("adledger.events.v1") && builder.getMessageType(i).getName().equals("ClickEvent")) {
                    DescriptorProto.Builder message = builder.getMessageType(i).toBuilder();
                    mutation.apply(message);
                    builder.setMessageType(i, message);
                }
            }
            out.add(builder.build());
        }
        return out;
    }

    private static int indexOf(DescriptorProto.Builder message, String fieldName) {
        for (int i = 0; i < message.getFieldCount(); i++) {
            if (message.getField(i).getName().equals(fieldName)) {
                return i;
            }
        }
        throw new IllegalArgumentException(fieldName);
    }

    private static List<FileDescriptorProto> currentProtos() {
        return CURRENT.stream().map(FileDescriptor::toProto).toList();
    }

    private static FileDescriptorSet load(String baseline) throws IOException {
        try (InputStream in = ContractCompatibilityTest.class.getResourceAsStream("/baseline/" + baseline + ".desc")) {
            return FileDescriptorSet.parseFrom(in);
        }
    }

    private static byte[] golden(String name) throws IOException {
        try (InputStream in = ContractCompatibilityTest.class.getResourceAsStream("/golden/" + name)) {
            return in.readAllBytes();
        }
    }

    /** descriptor set을 실제 Descriptor로 만든다. 계약 파일끼리는 import가 없다는 전제를 둔다. */
    private static Map<String, Descriptor> descriptors(FileDescriptorSet set) throws Exception {
        Map<String, Descriptor> out = new HashMap<>();
        for (FileDescriptorProto proto : set.getFileList()) {
            FileDescriptor file = FileDescriptor.buildFrom(proto, new FileDescriptor[0]);
            file.getMessageTypes().forEach(m -> out.put(m.getFullName(), m));
        }
        return out;
    }
}
