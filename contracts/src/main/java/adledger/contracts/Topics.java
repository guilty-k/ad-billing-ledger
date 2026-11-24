package adledger.contracts;

/**
 * 토픽 이름. 메이저 버전을 이름에 넣어, 호환되지 않는 변경은 새 토픽으로 나란히 운영한다.
 */
public final class Topics {
    public static final String CLICK = "ad.click.v1";
    public static final String CLICK_DLT = "ad.click.v1.dlt";
    public static final String IMPRESSION = "ad.impression.v1";

    /** 메시지 타입을 알려 주는 헤더. 값은 proto 전체 이름(예: adledger.events.v1.ClickEvent). */
    public static final String HEADER_MESSAGE_TYPE = "x-message-type";

    private Topics() {
    }
}
