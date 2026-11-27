package app.mayak.transfer;

enum Channel {
    QR("QR-коды", "▦", "Экран → камера", "Файл, текст или код", 0xffffc685),
    SOUND("Звук", "≋", "Динамик → микрофон", "Текст, код или файл до 256 Б", 0xffd2c5ff),
    FLASH("Вспышки", "✦", "Фонарик → камера", "Пробный режим · код 1 Б", 0xffa5e4ff);

    final String label;
    final String icon;
    final String route;
    final String hint;
    final int color;

    Channel(String label, String icon, String route, String hint, int color) {
        this.label = label;
        this.icon = icon;
        this.route = route;
        this.hint = hint;
        this.color = color;
    }

    boolean supports(Protocol.Payload payload) {
        if (payload == null) return false;
        return switch (this) {
            case QR -> true;
            case SOUND -> payload.bytes.length <= Protocol.MAX_SOUND;
            case FLASH -> payload.kind == Protocol.Kind.CODE;
        };
    }
}
