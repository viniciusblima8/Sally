/*
 * Sally - Mini Carro ESP32-C3 Super Mini - BLE + 2x Servo MG90S + OLED 0.96" I2C (128x64)
 *
 * Pinagem configurada na Expansion Board:
 *  - Roda Direita (Servo MG90S):  GPIO 0
 *  - Roda Esquerda (Servo MG90S): GPIO 1
 *  - Display OLED SDA:            GPIO 5  (se a tela nao acender, inverta 5 e 6 abaixo)
 *  - Display OLED SCL:            GPIO 6
 *
 * SEGURANCA DE MOVIMENTO:
 *  - Ao ligar ou quando parado, os servos ficam DESATIVADOS (detach + sinal LOW),
 *    evitando qualquer giro indesejado ou vibracao em repouso.
 *  - O carrinho so movimenta enquanto recebe comandos dos botoes do aplicativo.
 *  - Watchdog de 500 ms: se o botao for solto (ou o sinal BLE cair), os servos
 *    param e sao desativados automaticamente.
 *
 * Comandos aceitos via BLE ou Monitor Serial (115200 baud):
 *  - 'F'  : Frente reto
 *  - 'B'  : Re reto
 *  - 'L'  : Girar no eixo a esquerda
 *  - 'R'  : Girar no eixo a direita
 *  - 'FL' : Curva a esquerda andando para frente
 *  - 'FR' : Curva a direita andando para frente
 *  - 'BL' : Curva a esquerda andando de re
 *  - 'BR' : Curva a direita andando de re
 *  - 'S'  : Parar imediatamente e desativar PWM dos servos
 *  - 'D:<0-180>' : Posicionar servo direito  (ex: D:90)
 *  - 'E:<0-180>' : Posicionar servo esquerdo (ex: E:90)
 */

#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include <ESP32Servo.h>

#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>

// ===================== CONFIGURACAO DE PINOS =====================
constexpr int PIN_SERVO_DIREITO  = 0;
constexpr int PIN_SERVO_ESQUERDO = 1;

// Se a tela OLED nao iniciar, tente inverter SDA=6 e SCL=5
constexpr int PIN_OLED_SDA       = 5;
constexpr int PIN_OLED_SCL       = 6;

// ===================== CONFIGURACAO DO OLED ======================
constexpr int SCREEN_WIDTH  = 128;
constexpr int SCREEN_HEIGHT = 64;
constexpr int OLED_RESET    = -1;

Adafruit_SSD1306 display(SCREEN_WIDTH, SCREEN_HEIGHT, &Wire, OLED_RESET);
bool oledOk = false;

// ===================== CONFIGURACAO DOS SERVOS ===================
constexpr int SERVO_NEUTRO        = 90;
constexpr int SERVO_AVANCO        = 180;
constexpr int SERVO_RECUO         = 0;
// Velocidade reduzida na roda interna durante curvas em movimento
// (ajuste entre 90 = curva bem fechada e 135 = curva mais aberta)
constexpr int SERVO_CURVA_AVANCO  = 112;
constexpr int SERVO_CURVA_RECUO   = 68;

// Como as rodas ficam montadas em lados opostos, uma gira invertida em relacao a outra.
// Se alguma roda girar ao contrario, mude o valor correspondente para true/false.
constexpr bool INVERTER_DIREITO  = true;
constexpr bool INVERTER_ESQUERDO = false;

// Tempo maximo (ms) sem novo comando de botao antes de parar automaticamente
constexpr unsigned long WATCHDOG_MOVIMENTO_MS = 1200;
// Tempo (ms) para soltar o PWM apos um comando manual de angulo (D:/E:)
constexpr unsigned long TIMEOUT_ANGULO_MS     = 600;

Servo servoDireito;
Servo servoEsquerdo;

bool servosAtivos          = false;
bool modoMovimentoAtivo    = false;
bool modoAnguloManualAtivo = false;
unsigned long ultimoCmdMs  = 0;

int valorDireito  = SERVO_NEUTRO;
int valorEsquerdo = SERVO_NEUTRO;

// ===================== CONFIGURACAO DO BLE (NUS) =================
#define BLE_DEVICE_NAME "Sally"
#define SERVICE_UUID    "6E400001-B5A3-F393-E0A9-E50E24DCCA9E"
#define CHAR_UUID_RX    "6E400002-B5A3-F393-E0A9-E50E24DCCA9E" // Celular -> ESP32 (Write)
#define CHAR_UUID_TX    "6E400003-B5A3-F393-E0A9-E50E24DCCA9E" // ESP32 -> Celular (Notify)

BLEServer*         pServer  = nullptr;
BLECharacteristic* pTxChar  = nullptr;

volatile bool bleConectado        = false;
bool          bleConectadoAntes   = false;
volatile bool atualizarTelaFlag   = true;
String        comandoPendente     = "";
volatile bool temComandoPendente  = false;
String        statusAtual         = "PARADO";

// ===================== CONTROLE DOS SERVOS =======================
void ativarServosSeNecessario() {
  if (!servosAtivos) {
    servoDireito.setPeriodHertz(50);
    servoEsquerdo.setPeriodHertz(50);
    servoDireito.attach(PIN_SERVO_DIREITO, 500, 2400);
    servoEsquerdo.attach(PIN_SERVO_ESQUERDO, 500, 2400);
    servosAtivos = true;
  }
}

void desativarServos() {
  if (servosAtivos) {
    servoDireito.detach();
    servoEsquerdo.detach();
    servosAtivos = false;
  }
  pinMode(PIN_SERVO_DIREITO, OUTPUT);
  pinMode(PIN_SERVO_ESQUERDO, OUTPUT);
  digitalWrite(PIN_SERVO_DIREITO, LOW);
  digitalWrite(PIN_SERVO_ESQUERDO, LOW);
}

int aplicarInversao(int angulo, bool inverter) {
  angulo = constrain(angulo, 0, 180);
  return inverter ? (180 - angulo) : angulo;
}

void acionarMovimento(int dir, int esq, const String& novoStatus) {
  ativarServosSeNecessario();

  int novoDir = constrain(dir, 0, 180);
  int novoEsq = constrain(esq, 0, 180);

  servoDireito.write(novoDir);
  servoEsquerdo.write(novoEsq);

  bool mudou = (novoDir != valorDireito) || (novoEsq != valorEsquerdo) || (statusAtual != novoStatus);
  valorDireito  = novoDir;
  valorEsquerdo = novoEsq;
  statusAtual   = novoStatus;

  modoMovimentoAtivo    = true;
  modoAnguloManualAtivo = false;
  ultimoCmdMs           = millis();

  if (mudou) {
    atualizarTelaFlag = true;
  }
}

void acionarAnguloManual(int dir, int esq, const String& novoStatus) {
  ativarServosSeNecessario();

  valorDireito  = constrain(dir, 0, 180);
  valorEsquerdo = constrain(esq, 0, 180);

  servoDireito.write(valorDireito);
  servoEsquerdo.write(valorEsquerdo);

  statusAtual           = novoStatus;
  modoMovimentoAtivo    = false;
  modoAnguloManualAtivo = true;
  ultimoCmdMs           = millis();
  atualizarTelaFlag     = true;
}

void pararCarro() {
  desativarServos();
  bool mudou = (statusAtual != "PARADO") || (valorDireito != SERVO_NEUTRO) || (valorEsquerdo != SERVO_NEUTRO);
  valorDireito          = SERVO_NEUTRO;
  valorEsquerdo         = SERVO_NEUTRO;
  statusAtual           = "PARADO";
  modoMovimentoAtivo    = false;
  modoAnguloManualAtivo = false;
  if (mudou) {
    atualizarTelaFlag = true;
  }
}

void moverFrente() {
  acionarMovimento(
    aplicarInversao(SERVO_AVANCO, INVERTER_DIREITO),
    aplicarInversao(SERVO_AVANCO, INVERTER_ESQUERDO),
    "FRENTE"
  );
}

void moverRe() {
  acionarMovimento(
    aplicarInversao(SERVO_RECUO, INVERTER_DIREITO),
    aplicarInversao(SERVO_RECUO, INVERTER_ESQUERDO),
    "RE"
  );
}

void virarEsquerda() {
  acionarMovimento(
    aplicarInversao(SERVO_AVANCO, INVERTER_DIREITO),
    aplicarInversao(SERVO_RECUO,  INVERTER_ESQUERDO),
    "ESQUERDA"
  );
}

void virarDireita() {
  acionarMovimento(
    aplicarInversao(SERVO_RECUO,  INVERTER_DIREITO),
    aplicarInversao(SERVO_AVANCO, INVERTER_ESQUERDO),
    "DIREITA"
  );
}

void moverFrenteEsquerda() {
  acionarMovimento(
    aplicarInversao(SERVO_AVANCO,       INVERTER_DIREITO),
    aplicarInversao(SERVO_CURVA_AVANCO, INVERTER_ESQUERDO),
    "FRENTE+ESQ"
  );
}

void moverFrenteDireita() {
  acionarMovimento(
    aplicarInversao(SERVO_CURVA_AVANCO, INVERTER_DIREITO),
    aplicarInversao(SERVO_AVANCO,       INVERTER_ESQUERDO),
    "FRENTE+DIR"
  );
}

void moverReEsquerda() {
  acionarMovimento(
    aplicarInversao(SERVO_RECUO,       INVERTER_DIREITO),
    aplicarInversao(SERVO_CURVA_RECUO, INVERTER_ESQUERDO),
    "RE+ESQ"
  );
}

void moverReDireita() {
  acionarMovimento(
    aplicarInversao(SERVO_CURVA_RECUO, INVERTER_DIREITO),
    aplicarInversao(SERVO_RECUO,       INVERTER_ESQUERDO),
    "RE+DIR"
  );
}

void enviarRespostaBLE(const String& msg) {
  if (bleConectado && pTxChar != nullptr) {
    pTxChar->setValue(msg);
    pTxChar->notify();
  }
}

void atualizarDisplay() {
  if (!oledOk) return;

  display.clearDisplay();
  display.setTextColor(SSD1306_WHITE);

  // Cabecalho
  display.setTextSize(1);
  display.setCursor(0, 0);
  display.println(F("SALLY - ESP32-C3"));
  display.drawLine(0, 10, 127, 10, SSD1306_WHITE);

  // Status BLE
  display.setCursor(0, 14);
  display.print(F("BLE: "));
  display.println(bleConectado ? F("CONECTADO") : F("AGUARDANDO..."));

  // Status de movimento em destaque
  display.setTextSize(2);
  display.setCursor(0, 28);
  display.println(statusAtual);

  // Estado dos servos
  display.setTextSize(1);
  display.setCursor(0, 52);
  if (!servosAtivos) {
    display.print(F("Servos: OFF (parado)"));
  } else {
    display.print(F("Dir(0):"));
    display.print(valorDireito);
    display.print(F(" Esq(1):"));
    display.print(valorEsquerdo);
  }

  display.display();
}

void processarComando(String cmd, bool responderBLE) {
  cmd.trim();
  cmd.toUpperCase();
  if (cmd.length() == 0) return;

  String statusAnterior = statusAtual;

  if (cmd == "F") {
    moverFrente();
  } else if (cmd == "B") {
    moverRe();
  } else if (cmd == "L") {
    virarEsquerda();
  } else if (cmd == "R") {
    virarDireita();
  } else if (cmd == "FL") {
    moverFrenteEsquerda();
  } else if (cmd == "FR") {
    moverFrenteDireita();
  } else if (cmd == "BL") {
    moverReEsquerda();
  } else if (cmd == "BR") {
    moverReDireita();
  } else if (cmd == "S") {
    pararCarro();
  } else if (cmd.startsWith("D:")) {
    int ang = cmd.substring(2).toInt();
    acionarAnguloManual(ang, valorEsquerdo, "DIR " + String(constrain(ang, 0, 180)));
  } else if (cmd.startsWith("E:")) {
    int ang = cmd.substring(2).toInt();
    acionarAnguloManual(valorDireito, ang, "ESQ " + String(constrain(ang, 0, 180)));
  } else {
    Serial.print(F("Comando desconhecido: "));
    Serial.println(cmd);
    if (responderBLE) enviarRespostaBLE("ERR:" + cmd + "\n");
    return;
  }

  // Evita poluir serial/BLE com repeticoes identicas do heartbeat
  if (statusAtual != statusAnterior || cmd.startsWith("D:") || cmd.startsWith("E:")) {
    Serial.print(F("Estado -> "));
    Serial.println(statusAtual);
    if (responderBLE) enviarRespostaBLE("OK:" + statusAtual + "\n");
  }
}

// ===================== CALLBACKS DO BLE ==========================
class MeuServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer* server) override {
    bleConectado = true;
    atualizarTelaFlag = true;
    Serial.println(F("Celular conectado via BLE!"));
  }

  void onDisconnect(BLEServer* server) override {
    bleConectado = false;
    atualizarTelaFlag = true;
    Serial.println(F("Celular desconectado."));
  }
};

class MeuRxCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* pCharacteristic) override {
    String valor = pCharacteristic->getValue();
    if (valor.length() > 0) {
      comandoPendente = valor;
      temComandoPendente = true;
    }
  }
};

// ===================== SETUP =====================================
void setup() {
  // Garante os pinos dos servos desligados (LOW) logo no primeiro instante do boot
  desativarServos();

  Serial.begin(115200);
  delay(500);
  Serial.println(F("\n=== Iniciando Sally (ESP32-C3 Super Mini) ==="));

  // 1) Inicializa I2C nos pinos 5 (SDA) e 6 (SCL) e o display OLED
  Wire.begin(PIN_OLED_SDA, PIN_OLED_SCL);
  if (display.begin(SSD1306_SWITCHCAPVCC, 0x3C)) {
    oledOk = true;
    Serial.println(F("OLED encontrado no endereco 0x3C."));
  } else if (display.begin(SSD1306_SWITCHCAPVCC, 0x3D)) {
    oledOk = true;
    Serial.println(F("OLED encontrado no endereco 0x3D."));
  } else {
    Serial.println(F("AVISO: Display OLED nao detectado nos pinos 5/6 (0x3C/0x3D)."));
  }

  // 2) Reserva os timers PWM do ESP32-C3, mantendo os servos DESATIVADOS ate receber comando
  ESP32PWM::allocateTimer(0);
  ESP32PWM::allocateTimer(1);
  pararCarro();

  // 3) Inicializa Bluetooth Low Energy (BLE)
  BLEDevice::init(BLE_DEVICE_NAME);
  pServer = BLEDevice::createServer();
  pServer->setCallbacks(new MeuServerCallbacks());

  BLEService* pService = pServer->createService(SERVICE_UUID);

  pTxChar = pService->createCharacteristic(
    CHAR_UUID_TX,
    BLECharacteristic::PROPERTY_NOTIFY
  );
  pTxChar->addDescriptor(new BLE2902());

  BLECharacteristic* pRxChar = pService->createCharacteristic(
    CHAR_UUID_RX,
    BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR
  );
  pRxChar->setCallbacks(new MeuRxCallbacks());

  pService->start();

  BLEAdvertising* pAdvertising = BLEDevice::getAdvertising();
  pAdvertising->addServiceUUID(SERVICE_UUID);
  pAdvertising->setScanResponse(true);
  BLEDevice::startAdvertising();

  Serial.print(F("BLE ativo! Procure por: "));
  Serial.println(F(BLE_DEVICE_NAME));
  Serial.println(F("Servos em repouso (OFF) ate clicar em um botao no app."));

  atualizarDisplay();
}

// ===================== LOOP ======================================
void loop() {
  // Processa comandos recebidos via BLE
  if (temComandoPendente) {
    temComandoPendente = false;
    String cmd = comandoPendente;
    comandoPendente = "";
    processarComando(cmd, true);
  }

  // Permite testar comandos pelo Monitor Serial (USB)
  if (Serial.available()) {
    String cmdSerial = Serial.readStringUntil('\n');
    processarComando(cmdSerial, false);
  }

  // Watchdog de seguranca: se o usuario soltar o botao ou perder sinal, para automaticamente
  unsigned long agora = millis();
  if (modoMovimentoAtivo && (agora - ultimoCmdMs >= WATCHDOG_MOVIMENTO_MS)) {
    pararCarro();
    Serial.println(F("Watchdog -> PARADO (servos OFF)"));
    enviarRespostaBLE("OK:PARADO\n");
  } else if (modoAnguloManualAtivo && (agora - ultimoCmdMs >= TIMEOUT_ANGULO_MS)) {
    desativarServos();
    modoAnguloManualAtivo = false;
    atualizarTelaFlag = true;
  }

  // Ao desconectar o celular, para imediatamente e volta a anunciar BLE
  if (!bleConectado && bleConectadoAntes) {
    pararCarro();
    delay(300);
    pServer->startAdvertising();
    Serial.println(F("BLE anunciando novamente..."));
    bleConectadoAntes = false;
  }

  if (bleConectado && !bleConectadoAntes) {
    bleConectadoAntes = true;
  }

  if (atualizarTelaFlag) {
    atualizarTelaFlag = false;
    atualizarDisplay();
  }

  delay(10);
}
