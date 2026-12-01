# Sally — Mini Carro ESP32-C3 Super Mini (BLE + Android Studio)

Projeto completo da **Sally**, um mini carro controlado via **Bluetooth Low Energy (BLE)** por aplicativo nativo Android (Kotlin), utilizando um **ESP32-C3 Super Mini** em uma expansion board, dois servos **MG90S** e um display **OLED 0.96" I2C (128x64)**.

## Estrutura do Repositório

- [`firmware/Sally/Sally.ino`](firmware/Sally/Sally.ino) — Código Arduino para o ESP32-C3 Super Mini (BLE Nordic UART Service anunciado como `Sally`, controle dos dois servos MG90S com `detach()` em repouso + watchdog de segurança de `1200 ms`, e status ao vivo no display OLED).
- [`android-app/`](android-app/) — Projeto nativo **Android Studio (Kotlin + Material 3 + BLE GATT)** com controle multi-touch (acelerador Frente/Trás de um lado e direção Esquerda/Direita do outro ao mesmo tempo para curvas em movimento).

---

## Hardware e Pinagem

| Componente | Pino ESP32-C3 Super Mini | Observação |
| :--- | :---: | :--- |
| Servo Roda Direita (MG90S) | `GPIO 0` | PWM 50 Hz (desativado quando parado) |
| Servo Roda Esquerda (MG90S) | `GPIO 1` | PWM 50 Hz (desativado quando parado) |
| Display OLED 0.96" I2C (`SDA`) | `GPIO 5` | Endereço automático `0x3C` / `0x3D` |
| Display OLED 0.96" I2C (`SCL`) | `GPIO 6` | Se não acender, inverter `5` ↔ `6` no código |

> **Nota sobre os servos MG90S:** Servos MG90S de **180° normais** possuem trava mecânica interna e giram apenas meia volta (`0°–180°`). Para rotação contínua como rodas, utilize **MG90S 360° (rotação contínua)** ou converta mecanicamente os MG90S 180° removendo a trava da engrenagem e fixando o potenciômetro no neutro.

---

## Configuração no Arduino IDE

1. Adicione a URL da Espressif em **Arquivo → Preferências → URLs Adicionais para Gerenciadores de Placas**:
   ```text
   https://espressif.github.io/arduino-esp32/package_esp32_index.json
   ```
2. Instale o pacote **esp32** by *Espressif Systems* (`3.3.13`).
3. Instale as bibliotecas no Gerenciador de Bibliotecas:
   - `ESP32Servo`
   - `Adafruit SSD1306` (e dependências `Adafruit GFX Library` / `Adafruit BusIO`)
4. Selecione em **Ferramentas**:
   - **Placa:** `Nologo ESP32C3 Super Mini`
   - **USB CDC On Boot:** `Enabled`
   - **Flash Mode:** `DIO`
   - **Partition Scheme:** `Huge APP (3MB No OTA/1MB SPIFFS)`

---

## Protocolo BLE (Nordic UART Service)

- **Nome BLE:** `Sally`
- **Service UUID:** `6E400001-B5A3-F393-E0A9-E50E24DCCA9E`
- **RX (Celular → Sally):** `6E400002-B5A3-F393-E0A9-E50E24DCCA9E`
- **TX (Sally → Celular, Notify):** `6E400003-B5A3-F393-E0A9-E50E24DCCA9E`

| Comando | Ação |
| :---: | :--- |
| `F` | Frente reto |
| `B` | Trás reto |
| `L` | Girar à esquerda |
| `R` | Girar à direita |
| `FL` / `FR` | Curva à esquerda / direita andando para frente |
| `BL` / `BR` | Curva à esquerda / direita andando de ré |
| `S` | Parar imediatamente e desativar PWM dos servos |

---

## Como compilar o App Android

1. Abra a pasta [`android-app/`](android-app/) no **Android Studio** (**File → Open**).
2. Aguarde o sync do Gradle (`8.13`, `compileSdk 36.1`, JDK 21).
3. Conecte o celular Android com Depuração USB e clique em **Run ▶** (ou gere o APK com `.\gradlew.bat assembleDebug`).
