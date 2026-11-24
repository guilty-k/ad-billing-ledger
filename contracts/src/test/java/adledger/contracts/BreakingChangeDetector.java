package adledger.contracts;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 기준선 스키마와 현재 스키마를 비교해, 이미 배포된 프로듀서·컨슈머를 깨뜨리는 변경을 찾는다.
 *
 * 허용: 필드·메시지·enum 값·RPC 추가.
 * 금지: 삭제, 필드 번호·타입·반복 여부·이름 변경, enum 값의 번호 변경, RPC 입출력 타입 변경.
 */
final class BreakingChangeDetector {

    static List<String> violations(Collection<FileDescriptorProto> baseline, Collection<FileDescriptorProto> current) {
        Index now = Index.of(current);
        Index before = Index.of(baseline);
        List<String> out = new ArrayList<>();

        before.messages.forEach((name, oldMessage) -> {
            DescriptorProto newMessage = now.messages.get(name);
            if (newMessage == null) {
                out.add("메시지 삭제: " + name);
                return;
            }
            Map<Integer, FieldDescriptorProto> newFields = new HashMap<>();
            newMessage.getFieldList().forEach(f -> newFields.put(f.getNumber(), f));
            for (FieldDescriptorProto oldField : oldMessage.getFieldList()) {
                String where = name + "." + oldField.getName() + "(#" + oldField.getNumber() + ")";
                FieldDescriptorProto newField = newFields.get(oldField.getNumber());
                if (newField == null) {
                    out.add("필드 삭제: " + where);
                    continue;
                }
                if (newField.getType() != oldField.getType() || !newField.getTypeName().equals(oldField.getTypeName())) {
                    out.add("필드 타입 변경: " + where + " " + oldField.getType() + " → " + newField.getType());
                }
                if (newField.getLabel() != oldField.getLabel()) {
                    out.add("필드 반복 여부 변경: " + where);
                }
                if (!newField.getName().equals(oldField.getName())) {
                    out.add("필드 이름 변경: " + where + " → " + newField.getName());
                }
                if (newField.hasOneofIndex() != oldField.hasOneofIndex()) {
                    out.add("필드 oneof 소속 변경: " + where);
                }
            }
        });

        before.enums.forEach((name, oldEnum) -> {
            EnumDescriptorProto newEnum = now.enums.get(name);
            if (newEnum == null) {
                out.add("enum 삭제: " + name);
                return;
            }
            Map<Integer, String> newValues = new HashMap<>();
            newEnum.getValueList().forEach(v -> newValues.put(v.getNumber(), v.getName()));
            for (EnumValueDescriptorProto oldValue : oldEnum.getValueList()) {
                String newName = newValues.get(oldValue.getNumber());
                if (newName == null) {
                    out.add("enum 값 삭제: " + name + "." + oldValue.getName());
                } else if (!newName.equals(oldValue.getName())) {
                    out.add("enum 값 이름 변경: " + name + "." + oldValue.getName() + " → " + newName);
                }
            }
        });

        before.methods.forEach((name, oldMethod) -> {
            MethodDescriptorProto newMethod = now.methods.get(name);
            if (newMethod == null) {
                out.add("RPC 삭제: " + name);
            } else if (!newMethod.getInputType().equals(oldMethod.getInputType())
                    || !newMethod.getOutputType().equals(oldMethod.getOutputType())
                    || newMethod.getClientStreaming() != oldMethod.getClientStreaming()
                    || newMethod.getServerStreaming() != oldMethod.getServerStreaming()) {
                out.add("RPC 시그니처 변경: " + name);
            }
        });
        return out;
    }

    private record Index(Map<String, DescriptorProto> messages,
                         Map<String, EnumDescriptorProto> enums,
                         Map<String, MethodDescriptorProto> methods) {

        static Index of(Collection<FileDescriptorProto> files) {
            Index index = new Index(new HashMap<>(), new HashMap<>(), new HashMap<>());
            for (FileDescriptorProto file : files) {
                if (file.getPackage().startsWith("google.")) {
                    continue;
                }
                String prefix = file.getPackage().isEmpty() ? "" : file.getPackage() + ".";
                file.getMessageTypeList().forEach(m -> index.addMessage(prefix, m));
                file.getEnumTypeList().forEach(e -> index.enums.put(prefix + e.getName(), e));
                for (ServiceDescriptorProto service : file.getServiceList()) {
                    service.getMethodList().forEach(m ->
                            index.methods.put(prefix + service.getName() + "/" + m.getName(), m));
                }
            }
            return index;
        }

        private void addMessage(String prefix, DescriptorProto message) {
            String name = prefix + message.getName();
            messages.put(name, message);
            message.getNestedTypeList().forEach(nested -> addMessage(name + ".", nested));
            message.getEnumTypeList().forEach(e -> enums.put(name + "." + e.getName(), e));
        }
    }

    private BreakingChangeDetector() {
    }
}
