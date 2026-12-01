# Готовые компоненты

| Компонент | Применение | Источник и лицензия |
|---|---|---|
| CameraX 1.4.2 | Область просмотра и низколатентный анализ кадров Android | [Android Developers](https://developer.android.com/media/camera/camerax) · Apache-2.0 |
| ZXing Core 3.5.3 | Кодирование и распознавание QR | [Исходники ZXing](https://github.com/zxing/zxing/tree/zxing-3.5.3) · Apache-2.0 |
| ggwave 0.4.3 | Акустическое кодирование и декодирование | [Релиз](https://github.com/ggerganov/ggwave/releases/tag/ggwave-v0.4.3), коммит `a38e38b7373f9adf45baf737a104206664b225a1` · [MIT](app/src/main/cpp/vendor/ggwave/LICENSE) |
| Reed-Solomon внутри ggwave | Коррекция ошибок звуковых кадров | [Лицензия компонента](app/src/main/cpp/vendor/ggwave/src/reed-solomon/LICENSE) |

Интеграция звука ориентировалась на [пример ggwave-java](https://github.com/ggerganov/ggwave-java). Проект использует собственный JNI-адаптер для двоичных пакетов и таймера Android.

На дизайн повлияли выбор канала и индикация приёма в [APCS](https://harsharaj-s.github.io/adaptive-physical-communication-system/docs/getting-started/USER_GUIDE.html), диагностика сигнала в [Chirp](https://chirp.hex.dance/), показ прогресса [Decimen](https://decimen.app/receive/) и область захвата источника света в [прототипе ETH Zürich](https://pub.tik.ee.ethz.ch/students/2014-HS/GA-2014-03.pdf#page=25). Оформление и иллюстрация линзы созданы для «Маяка».
