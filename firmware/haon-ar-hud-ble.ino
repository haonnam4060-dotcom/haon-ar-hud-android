/*
 * =====================================================================
 *  HAON AR HUD v2.1 — BLE Firmware  (ESP32-C3 SuperMini)
 * =====================================================================
 *  Arduino IDE settings:
 *    Tools > Board           : ESP32C3 Dev Module
 *    Tools > USB CDC On Boot : Enabled
 *    Tools > Serial Monitor  : 115200 baud
 *
 *  Wiring:
 *    OLED 0.96" I2C SSD1306 128x64 (address 0x3C / 0x3D auto-detect)
 *      SDA -> GPIO 7, SCL -> GPIO 6  (400 kHz)
 *    Tact switch (4-pin): one diagonal pair -> GND, the other -> GPIO 3
 *      (INPUT_PULLUP, pressed = LOW)
 *        short press            : cycles NAV / MSG / CLK / STAT screens
 *        long press (>= 1.2 s)  : FIND PHONE! -> notifies "FIND" to the phone
 *                                 + flashes FIND PHONE! on the OLED
 *
 *  BLE:
 *    Device name : HAON-AR-v2.1
 *    Service UUID: 4fafc201-1fb5-459e-8fcc-c5c9c331914b
 *    RX char UUID: beb5483e-36e1-4688-b7f5-ea07361b26a8  (WRITE | WRITE_NR)
 *    TX char UUID: beb5483f-36e1-4688-b7f5-ea07361b26a8  (NOTIFY | READ)
 *                  -> sends "FIND" when GPIO 3 is long-pressed
 *
 *  Protocol A — UTF-8 plain text, ONE BLE packet, 120 bytes or less (ASCII
 *  fallback, still fully supported):
 *    NAV|<dir>|<dist>|<line>          dir = U L R UL UR UT ARR
 *    MSG|<tag>|<line1>|<line2>        inverted tag banner + thick border box
 *    CLK|<hh:mm>|<yyyy-mm-dd>|<note>
 *    MODE|<0|1|2|3>                   0 NAV / 1 MSG / 2 CLK / 3 STAT
 *    MIRROR|<0|1>
 *    BRIGHT|<1..255>
 *
 *  Protocol B — 128x64 1-bit FRAME STREAMING (any Korean / emoji via phone!):
 *    The phone renders the whole 128x64 screen (1024 bytes, SSD1306 page
 *    layout: byte = page*128 + x, bit = y%8) and streams it in binary chunks
 *    on the SAME RX characteristic:
 *      chunk : [0xFE][0x55][0x01][page 0..7][offset 0..127][payload ...]
 *      flush : [0xFE][0x55][0x02]
 *    On flush the assembled frame is copied to the display buffer and shown
 *    immediately (mode = FRAME). Any text command or a short button press
 *    leaves FRAME mode again.
 *
 *  Screens:
 *    0 NAV  : 32x32 big arrow + auto-fitted distance + one-line guidance
 *    1 MSG  : inverted top banner + double-thick border box + 2 big lines
 *    2 CLK  : big clock + date + one-line note
 *    3 STAT : BLE state + device name + MAC address + waiting guide
 *    4 FRAME: last streamed 128x64 bitmap from the phone (Korean OK!)
 *    5 FIND : blinking FIND PHONE! while the long-press alert is active
 *
 *  Font (text protocol only): 3x5 pixel glyphs for A-Z, 0-9 and
 *        . : - ! / ? , + # % * = _ ( ) < >  Lowercase is drawn as uppercase.
 *        Anything else (Korean, emoji...) is skipped safely — use the FRAME
 *        protocol for Korean.
 *  Libraries: Wire.h + built-in BLE (BLEDevice / BLEServer / BLEUtils / BLE2902).
 * =====================================================================
 */

#include <Wire.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <string.h>
#include <stdio.h>

// ---------------------------------------------------------------- pins
#define SDA_PIN 7
#define SCL_PIN 6
#define BTN_PIN 3

// ---------------------------------------------------------------- BLE
#define DEVICE_NAME  "HAON-AR-v2.1"
#define SERVICE_UUID "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define RX_CHAR_UUID "beb5483e-36e1-4688-b7f5-ea07361b26a8"
#define TX_CHAR_UUID "beb5483f-36e1-4688-b7f5-ea07361b26a8"
#define MAX_PAYLOAD  120

// ------------------------------------------------- streamed 128x64 frame
#define FRAME_MAGIC1    0xFE
#define FRAME_MAGIC2    0x55
#define FRAME_SUB_CHUNK 0x01
#define FRAME_SUB_FLUSH 0x02
#define FRAME_BYTES     1024

// --------------------------------------------------------------- screens
#define MODE_FRAME 4
#define MODE_FIND  5

// ---------------------------------------------------- find-phone (GPIO 3)
#define FIND_LONGPRESS_MS 1200UL
#define FIND_FLASH_MS     2600UL
#define FIND_BLINK_MS      320UL

// ------------------------------------------------------- display tuning
// false = normal (2-reflection default), true = horizontally mirrored.
// Can also be toggled live from the phone with "MIRROR|1" / "MIRROR|0".
bool MIRROR = false;
// Left inset of all screens (0..120). Nudge the whole layout sideways if needed.
// NOTE: the phone preview uses the same value (START_X in the HTML). Keep in sync.
const int START_X = 4;

const int SCREEN_W = 128;
const int SCREEN_H = 64;
const int CW       = SCREEN_W - START_X;  // usable width
const int MAXW     = CW - 4;              // max width for centered text
const int BOX_MAXW = CW - 12;             // max width inside the MSG border box
const int NAV_X    = START_X + 38;        // right text area next to the 32px arrow
const int NAV_W    = SCREEN_W - NAV_X - 2;

// ---------------------------------------------------------------- state
uint8_t oledAddr   = 0x3C;
uint8_t brightness = 0xFF;                // SSD1306 contrast (max = 0xFF)
uint8_t buf[1024];                        // 128 x 64 pixels, page layout

volatile bool bleConnected = false;
volatile bool rxReady      = false;
volatile bool connChanged  = false;
char rxBuf[MAX_PAYLOAD + 1];

// Incoming 128x64 frame (assembled by the BLE RX callback, copied to buf on flush)
uint8_t frameStage[FRAME_BYTES];
volatile bool framePending = false;

// FIND PHONE! flashing state
bool     finding        = false;
bool     findInv        = false;
int      findReturnMode = 3;
uint32_t findStartMs    = 0;
uint32_t lastBlinkMs    = 0;

BLECharacteristic* pTxChar = NULL;        // TX notify ("FIND")

int mode = 3;                             // boot on STAT (waiting guide)

char navDir[5]   = "U";
char navDist[16] = "--";
char navLine[48] = "NO NAV DATA";

char msgTag[24] = "BLOCKY";
char msgL1[40]  = "NO MESSAGE";
char msgL2[40]  = "";

char clkTime[12] = "--:--";
char clkDate[16] = "NO DATE";
char clkNote[48] = "SYNC FROM PHONE";

char bleAddr[24] = "00:00:00:00:00:00";

// =====================================================================
//  3x5 pixel font  (A-Z, 0-9, space and basic symbols — 'K' included!)
//  Row format: 3 bits per row, bit2 = left column ... bit0 = right column.
// =====================================================================
struct Glyph {
  char c;
  uint8_t r[5];
};

const Glyph FONT[] = {
  {' ', {0, 0, 0, 0, 0}},
  {'.', {0, 0, 0, 0, 2}},
  {':', {0, 2, 0, 2, 0}},
  {'-', {0, 0, 7, 0, 0}},
  {'!', {2, 2, 2, 0, 2}},
  {'/', {1, 1, 2, 4, 4}},
  {'?', {7, 1, 2, 0, 2}},
  {',', {0, 0, 0, 2, 4}},
  {'+', {0, 2, 7, 2, 0}},
  {'#', {5, 7, 5, 7, 5}},
  {'%', {5, 1, 2, 4, 5}},
  {'*', {0, 5, 2, 5, 0}},
  {'=', {0, 7, 0, 7, 0}},
  {'_', {0, 0, 0, 0, 7}},
  {'(', {1, 2, 2, 2, 1}},
  {')', {4, 2, 2, 2, 4}},
  {'<', {1, 2, 4, 2, 1}},
  {'>', {4, 2, 1, 2, 4}},
  {'0', {7, 5, 5, 5, 7}},
  {'1', {2, 6, 2, 2, 7}},
  {'2', {7, 1, 7, 4, 7}},
  {'3', {7, 1, 7, 1, 7}},
  {'4', {5, 5, 7, 1, 1}},
  {'5', {7, 4, 7, 1, 7}},
  {'6', {7, 4, 7, 5, 7}},
  {'7', {7, 1, 1, 1, 1}},
  {'8', {7, 5, 7, 5, 7}},
  {'9', {7, 5, 7, 1, 7}},
  {'A', {2, 5, 7, 5, 5}},
  {'B', {6, 5, 6, 5, 6}},
  {'C', {7, 4, 4, 4, 7}},
  {'D', {6, 5, 5, 5, 6}},
  {'E', {7, 4, 7, 4, 7}},
  {'F', {7, 4, 7, 4, 4}},
  {'G', {7, 4, 5, 5, 7}},
  {'H', {5, 5, 7, 5, 5}},
  {'I', {7, 2, 2, 2, 7}},
  {'J', {1, 1, 1, 5, 7}},
  {'K', {5, 5, 6, 5, 5}},
  {'L', {4, 4, 4, 4, 7}},
  {'M', {5, 7, 7, 5, 5}},
  {'N', {5, 7, 7, 7, 5}},
  {'O', {7, 5, 5, 5, 7}},
  {'P', {7, 5, 7, 4, 4}},
  {'Q', {7, 5, 5, 7, 1}},
  {'R', {7, 5, 6, 5, 5}},
  {'S', {7, 4, 7, 1, 7}},
  {'T', {7, 2, 2, 2, 2}},
  {'U', {5, 5, 5, 5, 7}},
  {'V', {5, 5, 5, 5, 2}},
  {'W', {5, 5, 7, 7, 5}},
  {'X', {5, 5, 2, 5, 5}},
  {'Y', {5, 5, 2, 2, 2}},
  {'Z', {7, 1, 2, 4, 7}},
};
const int FONT_COUNT = sizeof(FONT) / sizeof(FONT[0]);

bool fontHas(char ch) {
  for (int i = 0; i < FONT_COUNT; i++) {
    if (FONT[i].c == ch) return true;
  }
  return false;
}

// =====================================================================
//  32x32 navigation arrow bitmaps (one bit per pixel, MSB = left)
// =====================================================================
const uint32_t ARROW_U[32] = {
  0x00000000UL, 0x00018000UL, 0x0003C000UL, 0x0007E000UL,
  0x001FF800UL, 0x003FFC00UL, 0x00FFFF00UL, 0x01FFFF80UL,
  0x03FFFFC0UL, 0x0FFFFFF0UL, 0x1FFFFFF8UL, 0x3FFFFFFCUL,
  0x000FF000UL, 0x000FF000UL, 0x000FF000UL, 0x000FF000UL,
  0x000FF000UL, 0x000FF000UL, 0x000FF000UL, 0x000FF000UL,
  0x000FF000UL, 0x000FF000UL, 0x000FF000UL, 0x000FF000UL,
  0x000FF000UL, 0x000FF000UL, 0x000FF000UL, 0x000FF000UL,
  0x000FF000UL, 0x000FF000UL, 0x000FF000UL, 0x000FF000UL,
};

const uint32_t ARROW_L[32] = {
  0x00000000UL, 0x00000000UL, 0x00100000UL, 0x00300000UL,
  0x00700000UL, 0x00700000UL, 0x00F00000UL, 0x01F00000UL,
  0x03F00000UL, 0x03F00000UL, 0x07F00000UL, 0x0FF00000UL,
  0x0FFFFFFFUL, 0x1FFFFFFFUL, 0x3FFFFFFFUL, 0x7FFFFFFFUL,
  0x7FFFFFFFUL, 0x3FFFFFFFUL, 0x1FFFFFFFUL, 0x0FFFFFFFUL,
  0x0FF00000UL, 0x07F00000UL, 0x03F00000UL, 0x03F00000UL,
  0x01F00000UL, 0x00F00000UL, 0x00700000UL, 0x00700000UL,
  0x00300000UL, 0x00100000UL, 0x00000000UL, 0x00000000UL,
};

const uint32_t ARROW_R[32] = {
  0x00000000UL, 0x00000000UL, 0x00000800UL, 0x00000C00UL,
  0x00000E00UL, 0x00000E00UL, 0x00000F00UL, 0x00000F80UL,
  0x00000FC0UL, 0x00000FC0UL, 0x00000FE0UL, 0x00000FF0UL,
  0xFFFFFFF0UL, 0xFFFFFFF8UL, 0xFFFFFFFCUL, 0xFFFFFFFEUL,
  0xFFFFFFFEUL, 0xFFFFFFFCUL, 0xFFFFFFF8UL, 0xFFFFFFF0UL,
  0x00000FF0UL, 0x00000FE0UL, 0x00000FC0UL, 0x00000FC0UL,
  0x00000F80UL, 0x00000F00UL, 0x00000E00UL, 0x00000E00UL,
  0x00000C00UL, 0x00000800UL, 0x00000000UL, 0x00000000UL,
};

const uint32_t ARROW_UL[32] = {
  0x00000000UL, 0x00FE0000UL, 0x007FF800UL, 0x003FFFF0UL,
  0x001FFFF8UL, 0x000FFFF8UL, 0x0007FFF8UL, 0x0003FFF8UL,
  0x0001FFF8UL, 0x0000FFF8UL, 0x0001FFF8UL, 0x0003FFFCUL,
  0x0007FFFCUL, 0x000FFFFCUL, 0x001FFFFCUL, 0x003FFFFCUL,
  0x007FFDFCUL, 0x00FFF8FEUL, 0x01FFF07EUL, 0x03FFE03EUL,
  0x07FFC01EUL, 0x0FFF800EUL, 0x1FFF0006UL, 0x3FFE0002UL,
  0x7FFC0000UL, 0xFFF80000UL, 0xFFF00000UL, 0x7FE00000UL,
  0x3FC00000UL, 0x1F800000UL, 0x0F000000UL, 0x06000000UL,
};

const uint32_t ARROW_UR[32] = {
  0x00000000UL, 0x00007F00UL, 0x001FFE00UL, 0x0FFFFC00UL,
  0x1FFFF800UL, 0x1FFFF000UL, 0x1FFFE000UL, 0x1FFFC000UL,
  0x1FFF8000UL, 0x1FFF0000UL, 0x1FFF8000UL, 0x3FFFC000UL,
  0x3FFFE000UL, 0x3FFFF000UL, 0x3FFFF800UL, 0x3FFFFC00UL,
  0x3FBFFE00UL, 0x7F1FFF00UL, 0x7E0FFF80UL, 0x7C07FFC0UL,
  0x7803FFE0UL, 0x7001FFF0UL, 0x6000FFF8UL, 0x40007FFCUL,
  0x00003FFEUL, 0x00001FFFUL, 0x00000FFFUL, 0x000007FEUL,
  0x000003FCUL, 0x000001F8UL, 0x000000F0UL, 0x00000060UL,
};

const uint32_t ARROW_UT[32] = {
  0x00000000UL, 0x00000000UL, 0x00000000UL, 0x000FF000UL,
  0x003FFC00UL, 0x00FFFF00UL, 0x01FFFF80UL, 0x03FFFFC0UL,
  0x07FFFFE0UL, 0x07FFFFE0UL, 0x0FF81FF0UL, 0x0FE007F0UL,
  0x0FE007F0UL, 0x1FC003F8UL, 0x1FC003F8UL, 0x1FC003F8UL,
  0x1FC003F8UL, 0x1FC003F8UL, 0x1FC003F8UL, 0x1FC003F8UL,
  0x1FC003F8UL, 0x1FC003F8UL, 0x1FC003F8UL, 0x1FC003F8UL,
  0x1FC003F8UL, 0xFFFF03F8UL, 0xFFFC03F8UL, 0xFFF803F8UL,
  0x3FE003F8UL, 0x1FC003F8UL, 0x070003F8UL, 0x000003F8UL,
};

const uint32_t ARROW_ARR[32] = {
  0x00000000UL, 0x00000000UL, 0x00000000UL, 0x01F81F80UL,
  0x1FF81F80UL, 0x1FF81F80UL, 0x1FF81F80UL, 0x1FF81F80UL,
  0x1FF81F80UL, 0x1E07E07EUL, 0x1E07E07EUL, 0x1E07E07EUL,
  0x1E07E07EUL, 0x1E07E07EUL, 0x1E07E07EUL, 0x1FF81F80UL,
  0x1FF81F80UL, 0x1FF81F80UL, 0x1FF81F80UL, 0x1FF81F80UL,
  0x1FF81F80UL, 0x1E000000UL, 0x1E000000UL, 0x1E000000UL,
  0x1E000000UL, 0x1E000000UL, 0x1E000000UL, 0x1E000000UL,
  0x1E000000UL, 0x1E000000UL, 0x1E000000UL, 0x1E000000UL,
};

// =====================================================================
//  SSD1306 128x64 over I2C (no external display library)
// =====================================================================
void cmd(uint8_t c) {
  Wire.beginTransmission(oledAddr);
  Wire.write(0x00);
  Wire.write(c);
  Wire.endTransmission();
}

void oledSetBrightness(uint8_t b) {
  cmd(0x81);
  cmd(b);
}

void oledSetMirror(bool mirror) {
  cmd(mirror ? 0xA0 : 0xA1);
}

void oledInit() {
  uint8_t initSeq[] = {
    0xAE, 0xD5, 0x80, 0xA8, 0x3F, 0xD3, 0x00, 0x40,
    0x8D, 0x14, 0x20, 0x00,
    (uint8_t)(MIRROR ? 0xA0 : 0xA1), 0xC8,
    0xDA, 0x12, 0x81, brightness,   // contrast = brightness (default 0xFF)
    0xD9, 0xF1, 0xDB, 0x40, 0xA4, 0xA6, 0xAF
  };
  for (size_t i = 0; i < sizeof(initSeq); i++) cmd(initSeq[i]);
}

bool i2cProbe(uint8_t addr) {
  Wire.beginTransmission(addr);
  return (Wire.endTransmission() == 0);
}

// =====================================================================
//  128x64 framebuffer helpers
// =====================================================================
void clearBuf() {
  memset(buf, 0, sizeof(buf));
}

void setPx(int x, int y, bool on) {
  if (x < 0 || x >= SCREEN_W || y < 0 || y >= SCREEN_H) return;
  uint16_t idx = (y / 8) * SCREEN_W + x;
  uint8_t mask = (uint8_t)(1 << (y % 8));
  if (on) buf[idx] |= mask;
  else    buf[idx] &= (uint8_t)~mask;
}

void fillRect(int x0, int y0, int x1, int y1, bool on) {
  for (int y = y0; y <= y1; y++)
    for (int x = x0; x <= x1; x++)
      setPx(x, y, on);
}

void drawRect(int x0, int y0, int x1, int y1, int t, bool on) {
  for (int y = y0; y <= y1; y++)
    for (int x = x0; x <= x1; x++)
      if (x - x0 < t || x1 - x < t || y - y0 < t || y1 - y < t)
        setPx(x, y, on);
}

void hline(int x0, int x1, int y, bool on) {
  for (int x = x0; x <= x1; x++) setPx(x, y, on);
}

void flush() {
  cmd(0x21); cmd(0); cmd(127);   // column address range
  cmd(0x22); cmd(0); cmd(7);     // page address range
  for (int i = 0; i < 1024; i += 16) {
    Wire.beginTransmission(oledAddr);
    Wire.write(0x40);
    for (int j = 0; j < 16; j++) Wire.write(buf[i + j]);
    Wire.endTransmission();
  }
}

// =====================================================================
//  Text engine (3x5 glyphs, integer scaling)
// =====================================================================
// Uppercase, map '|' -> '/', keep only glyphs that exist in FONT.
// Non-ASCII bytes (Korean UTF-8 etc.) and unknown symbols are skipped.
int sanitizeText(const char* in, char* out, int cap) {
  int n = 0;
  if (in == NULL) { out[0] = '\0'; return 0; }
  for (int i = 0; in[i] != '\0' && n < cap - 1; i++) {
    char ch = in[i];
    if ((unsigned char)ch >= 0x80) continue;   // skip multi-byte UTF-8 (Korean etc.)
    if (ch >= 'a' && ch <= 'z') ch -= 32;      // lowercase -> uppercase
    if (ch == '|') ch = '/';                   // keep delimiters out of text
    if (!fontHas(ch)) continue;                // skip unsupported symbols
    out[n++] = ch;
  }
  out[n] = '\0';
  return n;
}

// true when the sanitized string has at least one visible (non-space) glyph
bool hasVisible(const char* s) {
  for (; *s != '\0'; s++) if (*s != ' ') return true;
  return false;
}

void drawChar(int x, int y, char ch, int scale, bool invert) {
  if (ch >= 'a' && ch <= 'z') ch -= 32;
  for (int i = 0; i < FONT_COUNT; i++) {
    if (FONT[i].c != ch) continue;
    for (int r = 0; r < 5; r++) {
      for (int c = 0; c < 3; c++) {
        if (FONT[i].r[r] & (1 << (2 - c))) {
          for (int dy = 0; dy < scale; dy++)
            for (int dx = 0; dx < scale; dx++)
              setPx(x + c * scale + dx, y + r * scale + dy, !invert);
        }
      }
    }
    return;
  }
}

// Width of N glyphs at the given scale (no trailing gap).
int textW(int len, int scale) {
  return len > 0 ? len * 4 * scale - scale : 0;
}

// Pick the largest scale <= maxScale that fits maxW. If even scale 1 is too wide,
// clip the output to the characters that fit (*outLen).
int fitScale(int len, int maxW, int maxScale, int* outLen) {
  for (int sc = maxScale; sc >= 1; sc--) {
    int maxChars = (maxW + sc) / (4 * sc);
    if (maxChars < 1) maxChars = 1;
    if (len <= maxChars) { *outLen = len; return sc; }
  }
  int maxChars = (maxW + 1) / 4;
  if (maxChars < 1) maxChars = 1;
  *outLen = (len < maxChars) ? len : maxChars;
  return 1;
}

void drawCentered(const char* s, int len, int y, int scale, bool invert) {
  int w = textW(len, scale);
  int x = START_X + (CW - w) / 2;
  for (int i = 0; i < len; i++) drawChar(x + i * 4 * scale, y, s[i], scale, invert);
}

// Sanitize raw (fallback when empty), fit inside maxW / maxScale, and draw it
// centered horizontally in the band [yBand, yBand + bandH).
int drawTextInBand(const char* raw, const char* fallback, int yBand, int bandH,
                   int maxW, int maxScale, bool invert) {
  char s[64];
  int len = sanitizeText(raw, s, sizeof(s));
  if (!hasVisible(s) && fallback != NULL && fallback[0] != '\0')
    len = sanitizeText(fallback, s, sizeof(s));
  if (!hasVisible(s)) return 0;
  int outLen = 0;
  int sc = fitScale(len, maxW, maxScale, &outLen);
  int w = textW(outLen, sc);
  int x = START_X + (CW - w) / 2;
  int y = yBand + (bandH - 5 * sc) / 2;
  for (int i = 0; i < outLen; i++) drawChar(x + i * 4 * sc, y, s[i], sc, invert);
  return sc;
}

void drawBitmap32(int x0, int y0, const uint32_t* rows) {
  for (int r = 0; r < 32; r++) {
    uint32_t v = rows[r];
    if (v == 0) continue;
    for (int c = 0; c < 32; c++) {
      if ((v >> (31 - c)) & 1UL) setPx(x0 + c, y0 + r, true);
    }
  }
}

const uint32_t* arrowFor(const char* dir) {
  if (strcmp(dir, "L") == 0)   return ARROW_L;
  if (strcmp(dir, "R") == 0)   return ARROW_R;
  if (strcmp(dir, "UL") == 0)  return ARROW_UL;
  if (strcmp(dir, "UR") == 0)  return ARROW_UR;
  if (strcmp(dir, "UT") == 0)  return ARROW_UT;
  if (strcmp(dir, "ARR") == 0) return ARROW_ARR;
  return ARROW_U;
}

// =====================================================================
//  Screens
// =====================================================================
void drawNavScreen() {
  // 32x32 arrow at the left
  drawBitmap32(START_X + 1, 5, arrowFor(navDir));

  // big distance text on the right of the arrow
  char s[64];
  int len = sanitizeText(navDist, s, sizeof(s));
  if (!hasVisible(s)) len = sanitizeText("--", s, sizeof(s));
  int outLen = 0;
  int sc = fitScale(len, NAV_W, 4, &outLen);
  int w = textW(outLen, sc);
  int x = NAV_X + (NAV_W - w) / 2;
  int y = (42 - 5 * sc) / 2;
  for (int i = 0; i < outLen; i++) drawChar(x + i * 4 * sc, y, s[i], sc, false);

  // separator + one-line guidance
  hline(START_X, 127, 42, true);
  drawTextInBand(navLine, "", 44, 20, MAXW, 2, false);
}

void drawMsgScreen() {
  // inverted top banner with the tag (black text on white bar)
  fillRect(START_X, 0, 127, 11, true);
  drawTextInBand(msgTag, "BLOCKY", 0, 12, MAXW, 2, true);

  // thick emphasis box (2px border)
  drawRect(START_X, 14, 127, 63, 2, true);

  // two big centered lines
  char s1[64];
  char s2[64];
  int n1 = sanitizeText(msgL1, s1, sizeof(s1));
  if (!hasVisible(s1)) n1 = sanitizeText("NO MESSAGE", s1, sizeof(s1));
  int n2 = sanitizeText(msgL2, s2, sizeof(s2));
  if (!hasVisible(s2)) n2 = 0;

  int o1 = 0, o2 = 0;
  int sc1 = fitScale(n1, BOX_MAXW, 4, &o1);
  int sc2 = 0;
  if (n2 > 0) sc2 = fitScale(n2, BOX_MAXW, 3, &o2);

  // inner area: y 16..61 (46 px tall)
  int total = 5 * sc1 + (n2 > 0 ? (3 + 5 * sc2) : 0);
  int y0 = 16 + (46 - total) / 2;

  drawCentered(s1, o1, y0, sc1, false);
  if (n2 > 0) drawCentered(s2, o2, y0 + 5 * sc1 + 3, sc2, false);
}

void drawClkScreen() {
  drawTextInBand(clkTime, "--:--", 0, 28, MAXW, 5, false);    // big clock
  drawTextInBand(clkDate, "NO DATE", 31, 10, MAXW, 2, false); // date
  hline(START_X, 127, 45, true);
  drawTextInBand(clkNote, "", 48, 14, MAXW, 2, false);        // one-line note
}

void drawStatScreen() {
  fillRect(START_X, 0, 127, 11, true);
  drawTextInBand("BLE STATUS", "", 0, 12, MAXW, 2, true);

  drawTextInBand(bleConnected ? "CONNECTED" : "WAITING...", "", 16, 10, MAXW, 2, false);
  drawTextInBand(DEVICE_NAME, "", 29, 10, MAXW, 2, false);

  char addrLine[48];
  snprintf(addrLine, sizeof(addrLine), "MAC %s", bleAddr);
  drawTextInBand(addrLine, "", 42, 5, MAXW, 1, false);

  drawTextInBand(bleConnected ? "PHONE LINKED" : "WAITING FOR PHONE", "", 51, 12, MAXW, 2, false);
}

// Blinking FIND PHONE! screen (shown for FIND_FLASH_MS after a long press)
// findInv = true  -> white screen, black text (flash ON)
// findInv = false -> black screen, white text (flash OFF)
void drawFindScreen() {
  if (findInv) {
    fillRect(0, 0, SCREEN_W - 1, SCREEN_H - 1, true);
    drawTextInBand("FIND PHONE!", "", 14, 26, MAXW, 2, true);
    drawTextInBand("CHECK YOUR PHONE", "", 44, 14, MAXW, 1, true);
  } else {
    drawTextInBand("FIND PHONE!", "", 14, 26, MAXW, 2, false);
    drawTextInBand("CHECK YOUR PHONE", "", 44, 14, MAXW, 1, false);
  }
}

void redraw() {
  if (mode == MODE_FRAME) {
    // buf already holds the frame streamed from the phone
    flush();
    return;
  }
  clearBuf();
  if (mode == 0)            drawNavScreen();
  else if (mode == 1)       drawMsgScreen();
  else if (mode == 2)       drawClkScreen();
  else if (mode == MODE_FIND) drawFindScreen();
  else                      drawStatScreen();
  flush();
}

const char* modeName(int m) {
  if (m == 0) return "NAV";
  if (m == 1) return "MSG";
  if (m == 2) return "CLK";
  if (m == MODE_FRAME) return "FRAME";
  if (m == MODE_FIND)  return "FIND";
  return "STAT";
}

// Send "FIND" to the phone over TX_CHAR_UUID (NOTIFY).
void sendFindNotify() {
  if (pTxChar == NULL) return;
  static const char* msg = "FIND";
  pTxChar->setValue((uint8_t*)msg, strlen(msg));
  pTxChar->notify();
  Serial.println("BTN LONG -> TX NOTIFY: FIND");
}

// Start (or extend) the FIND PHONE! flash and wake the phone.
void triggerFind() {
  sendFindNotify();
  if (finding) {
    findStartMs = millis();
    return;
  }
  finding        = true;
  findInv        = false;
  findReturnMode = (mode == MODE_FIND) ? 3 : mode;
  findStartMs    = millis();
  lastBlinkMs    = millis();
  mode           = MODE_FIND;
  redraw();
  Serial.println("BTN LONG -> FIND PHONE! (OLED flash)");
}

// Short press: cycle through the text screens (leaves FRAME / FIND mode).
void cycleModeByButton() {
  if (finding) return;
  if (mode == MODE_FRAME || mode == MODE_FIND) mode = 0;
  else mode = (mode + 1) & 3;
  Serial.printf("BTN -> MODE %d (%s)\n", mode, modeName(mode));
  redraw();
}

// =====================================================================
//  BLE callbacks
// =====================================================================
class RxCallbacks : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* pCharacteristic) override {
    const uint8_t* data = pCharacteristic->getData();
    size_t n = pCharacteristic->getLength();
    if (data == NULL || n == 0) return;

    // ---- Protocol B: binary 128x64 frame streaming ----
    //   chunk: [0xFE][0x55][0x01][page 0..7][offset 0..127][payload...]
    //   flush: [0xFE][0x55][0x02]
    if (n >= 3 && data[0] == FRAME_MAGIC1 && data[1] == FRAME_MAGIC2) {
      if (data[2] == FRAME_SUB_CHUNK) {
        if (n < 6) return;                          // page + offset + >= 1 payload byte
        uint8_t page   = data[3];
        uint8_t offset = data[4];
        if (page > 7 || offset > 127) return;       // bounds check
        size_t len = n - 5;
        size_t room = (size_t)(128 - offset);
        if (len > room) len = room;                 // never write past the page
        memcpy(frameStage + (size_t)page * 128 + offset, data + 5, len);
      } else if (data[2] == FRAME_SUB_FLUSH) {
        memcpy(buf, frameStage, FRAME_BYTES);       // hand the finished frame to the display buffer
        framePending = true;
      }
      return;
    }

    // ---- Protocol A: plain text command (<= 120 bytes) ----
    if (n > MAX_PAYLOAD) {
      n = MAX_PAYLOAD;
      Serial.println("BLE RX: payload > 120 bytes, truncated");
    }
    for (size_t i = 0; i < n; i++) rxBuf[i] = (char)data[i];
    rxBuf[n] = '\0';
    rxReady = true;
  }
};

class ServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer* pServer) override {
    (void)pServer;
    bleConnected = true;
    connChanged = true;
    Serial.println("BLE: CONNECTED");
  }

  void onDisconnect(BLEServer* pServer) override {
    bleConnected = false;
    connChanged = true;
    Serial.println("BLE: DISCONNECTED -> RE-ADVERTISING");
    pServer->startAdvertising();   // auto re-advertise after disconnect
  }
};

// =====================================================================
//  Protocol parser:  NAV|..  MSG|..  CLK|..  MODE|..  MIRROR|..  BRIGHT|..
// =====================================================================
int splitFields(char* s, char** out, int maxN) {
  int n = 0;
  out[n++] = s;
  for (char* p = s; *p != '\0' && n < maxN; p++) {
    if (*p == '|') {
      *p = '\0';
      out[n++] = p + 1;
    }
  }
  return n;
}

char* trimInPlace(char* s) {
  while (*s == ' ' || *s == '\t') s++;
  int n = (int)strlen(s);
  while (n > 0 && (s[n - 1] == ' ' || s[n - 1] == '\t' || s[n - 1] == '\r' || s[n - 1] == '\n'))
    s[--n] = '\0';
  return s;
}

void copyField(char* dst, size_t cap, const char* src) {
  size_t i = 0;
  for (; src[i] != '\0' && i + 1 < cap; i++) dst[i] = src[i];
  dst[i] = '\0';
}

void toUpperInPlace(char* s) {
  for (int i = 0; s[i] != '\0'; i++)
    if (s[i] >= 'a' && s[i] <= 'z') s[i] -= 32;
}

bool validDir(const char* d) {
  return strcmp(d, "U") == 0 || strcmp(d, "L") == 0 || strcmp(d, "R") == 0 ||
         strcmp(d, "UL") == 0 || strcmp(d, "UR") == 0 || strcmp(d, "UT") == 0 ||
         strcmp(d, "ARR") == 0;
}

void processPayload(char* s) {
  Serial.print("BLE RX: ");
  Serial.println(s);

  // strip trailing CR/LF/space of the whole packet
  int slen = (int)strlen(s);
  while (slen > 0 && (s[slen - 1] == '\r' || s[slen - 1] == '\n' || s[slen - 1] == ' ' || s[slen - 1] == '\t'))
    s[--slen] = '\0';

  char* f[6];
  int nf = splitFields(s, f, 6);
  if (nf < 2) {
    Serial.println("  WARN: malformed payload (need CMD|...)");
    return;
  }

  char cmdName[8];
  copyField(cmdName, sizeof(cmdName), trimInPlace(f[0]));
  toUpperInPlace(cmdName);

  if (strcmp(cmdName, "NAV") == 0) {
    if (nf < 4) { Serial.println("  WARN: NAV needs 4 fields -> NAV|dir|dist|line"); return; }
    char d[8];
    copyField(d, sizeof(d), trimInPlace(f[1]));
    toUpperInPlace(d);
    if (!validDir(d)) {
      Serial.printf("  WARN: unknown dir '%s' -> U\n", d);
      strcpy(d, "U");
    }
    copyField(navDir, sizeof(navDir), d);
    copyField(navDist, sizeof(navDist), trimInPlace(f[2]));
    copyField(navLine, sizeof(navLine), trimInPlace(f[3]));
    mode = 0;
    Serial.printf("  NAV dir=%s dist=%s line=%s\n", navDir, navDist, navLine);
    redraw();
  } else if (strcmp(cmdName, "MSG") == 0) {
    if (nf < 4) { Serial.println("  WARN: MSG needs 4 fields -> MSG|tag|line1|line2"); return; }
    copyField(msgTag, sizeof(msgTag), trimInPlace(f[1]));
    copyField(msgL1, sizeof(msgL1), trimInPlace(f[2]));
    copyField(msgL2, sizeof(msgL2), trimInPlace(f[3]));
    mode = 1;
    Serial.printf("  MSG tag=%s l1=%s l2=%s\n", msgTag, msgL1, msgL2);
    redraw();
  } else if (strcmp(cmdName, "CLK") == 0) {
    if (nf < 4) { Serial.println("  WARN: CLK needs 4 fields -> CLK|hh:mm|yyyy-mm-dd|note"); return; }
    copyField(clkTime, sizeof(clkTime), trimInPlace(f[1]));
    copyField(clkDate, sizeof(clkDate), trimInPlace(f[2]));
    copyField(clkNote, sizeof(clkNote), trimInPlace(f[3]));
    mode = 2;
    Serial.printf("  CLK %s %s note=%s\n", clkTime, clkDate, clkNote);
    redraw();
  } else if (strcmp(cmdName, "MODE") == 0) {
    if (nf < 2) { Serial.println("  WARN: MODE needs MODE|0..3"); return; }
    int m = atoi(trimInPlace(f[1]));
    if (m < 0 || m > 3) { Serial.printf("  WARN: MODE %d out of range\n", m); return; }
    mode = m;
    Serial.printf("  MODE -> %d (%s)\n", mode, modeName(mode));
    redraw();
  } else if (strcmp(cmdName, "MIRROR") == 0) {
    if (nf < 2) { Serial.println("  WARN: MIRROR needs MIRROR|0..1"); return; }
    int v = atoi(trimInPlace(f[1]));
    MIRROR = (v != 0);
    oledSetMirror(MIRROR);
    Serial.printf("  MIRROR -> %d\n", MIRROR ? 1 : 0);
  } else if (strcmp(cmdName, "BRIGHT") == 0) {
    if (nf < 2) { Serial.println("  WARN: BRIGHT needs BRIGHT|1..255"); return; }
    int b = atoi(trimInPlace(f[1]));
    if (b < 1) b = 1;
    if (b > 255) b = 255;
    brightness = (uint8_t)b;
    oledSetBrightness(brightness);
    Serial.printf("  BRIGHT -> %u\n", brightness);
  } else {
    Serial.printf("  WARN: unknown command '%s'\n", cmdName);
  }
}

// =====================================================================
//  setup / loop
// =====================================================================
void setup() {
  Serial.begin(115200);
  delay(300);
  Serial.println();
  Serial.println("=== HAON AR HUD v2.1 BLE firmware ===");

  pinMode(BTN_PIN, INPUT_PULLUP);

  Wire.begin(SDA_PIN, SCL_PIN);
  Wire.setClock(400000);
  if (i2cProbe(0x3C))      oledAddr = 0x3C;
  else if (i2cProbe(0x3D)) oledAddr = 0x3D;
  else {
    oledAddr = 0x3C;
    Serial.println("I2C: OLED NOT FOUND (0x3C/0x3D)! CHECK SDA=GPIO7 SCL=GPIO6 VCC=3V3 GND");
  }
  Serial.printf("I2C: SDA=GPIO%d SCL=GPIO%d 400kHz OLED_ADDR=0x%02X\n", SDA_PIN, SCL_PIN, oledAddr);
  oledInit();

  // ---- BLE ----
  BLEDevice::init(DEVICE_NAME);
  BLEDevice::setMTU(512);                 // long single-packet writes from Web Bluetooth
  BLEServer* pServer = BLEDevice::createServer();
  pServer->setCallbacks(new ServerCallbacks());

  BLEService* pService = pServer->createService(SERVICE_UUID);
  BLECharacteristic* pRx = pService->createCharacteristic(
      RX_CHAR_UUID,
      BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_WRITE_NR);
  pRx->setCallbacks(new RxCallbacks());

  // TX notify characteristic: firmware -> phone ("FIND" on long press of GPIO 3)
  pTxChar = pService->createCharacteristic(
      TX_CHAR_UUID,
      BLECharacteristic::PROPERTY_NOTIFY | BLECharacteristic::PROPERTY_READ);
  pTxChar->addDescriptor(new BLE2902());

  pService->start();

  BLEAdvertising* pAdv = BLEDevice::getAdvertising();
  pAdv->addServiceUUID(SERVICE_UUID);
  pAdv->setScanResponse(true);            // name travels in the scan response
  pAdv->setMinPreferred(0x06);
  pAdv->setMinPreferred(0x12);
  pAdv->start();

  String addr = BLEDevice::getAddress().toString();
  strncpy(bleAddr, addr.c_str(), sizeof(bleAddr) - 1);
  bleAddr[sizeof(bleAddr) - 1] = '\0';

  Serial.printf("BLE: name=%s\n", DEVICE_NAME);
  Serial.printf("BLE: service=%s\n", SERVICE_UUID);
  Serial.printf("BLE: rx=%s (WRITE|WRITE_NR)\n", RX_CHAR_UUID);
  Serial.printf("BLE: tx=%s (NOTIFY|READ -> FIND)\n", TX_CHAR_UUID);
  Serial.printf("BLE: mac=%s mtu=%u\n", bleAddr, (unsigned)BLEDevice::getMTU());
  Serial.println("BLE: advertising... open the HAON-AR HUD app on the phone");
  Serial.printf("BTN: GPIO%d INPUT_PULLUP -> short: cycle screens / long(1.2s): FIND PHONE\n", BTN_PIN);

  redraw();
  Serial.println("READY (mode 3 STAT)");
}

void loop() {
  if (connChanged) {
    connChanged = false;
    if (mode == 3 && !finding) redraw();
  }

  if (rxReady) {
    rxReady = false;
    processPayload(rxBuf);
  }

  // A finished 128x64 frame arrived from the phone -> show it at once
  if (framePending) {
    framePending = false;
    mode = MODE_FRAME;
    flush();
    Serial.println("FRAME RX -> OLED (128x64)");
  }

  // ---- FIND PHONE! flashing for FIND_FLASH_MS ----
  uint32_t now = millis();
  if (finding) {
    if (now - findStartMs > FIND_FLASH_MS) {
      finding = false;
      mode = findReturnMode;
      redraw();
      Serial.println("FIND PHONE! done -> restore screen");
    } else if (now - lastBlinkMs > FIND_BLINK_MS) {
      lastBlinkMs = now;
      findInv = !findInv;
      redraw();
    }
  }

  // ---- Tact switch on GPIO 3: short press = cycle, long press (>=1.2s) = FIND PHONE ----
  static bool btnRaw = HIGH;
  static bool btnStable = HIGH;
  static uint32_t lastEdgeMs = 0;
  static uint32_t btnDownMs = 0;
  static bool longSent = false;

  bool cur = digitalRead(BTN_PIN);
  if (cur != btnRaw) {                       // debounce
    btnRaw = cur;
    lastEdgeMs = now;
  }
  if (now - lastEdgeMs >= 25 && btnStable != btnRaw) {
    btnStable = btnRaw;
    if (btnStable == LOW) {                  // pressed
      btnDownMs = now;
      longSent = false;
    } else {                                 // released
      if (!longSent) cycleModeByButton();    // short press
    }
  }
  if (btnStable == LOW && !longSent && (now - btnDownMs) >= FIND_LONGPRESS_MS) {
    longSent = true;
    triggerFind();
  }

  delay(5);
}
