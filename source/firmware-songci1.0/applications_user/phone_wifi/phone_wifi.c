#include <furi.h>
#include <gui/gui.h>
#include <input/input.h>
#include <furi_hal_serial.h>
#include <furi_hal_serial_control.h>
#include <string.h>
#include <stdio.h>

#define RX_CAP 2048
#define MAX_AP 12
#define PASS_MAX 63

typedef enum {
    ModeList,
    ModePass,
    ModeBusy,
} WifiMode;

typedef struct {
    FuriHalSerialHandle* serial;
    volatile uint8_t rx[RX_CAP];
    volatile uint16_t rx_len;
    char line[192];
    uint16_t line_len;
    char ssid[MAX_AP][33];
    char label[MAX_AP][22];
    char sec[MAX_AP][8];
    uint8_t ap_count;
    uint8_t selected;
    bool scanning;
    bool collecting;
    WifiMode mode;
    char pass[PASS_MAX + 1];
    uint8_t pass_len;
    uint8_t cursor;
    uint8_t glyph;
    char status[22];
} PhoneWifi;

static const char glyphs[] =
    "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789!@#$%^&*()-_=+[]{}.,? ";

static void phone_wifi_rx(FuriHalSerialHandle* handle, FuriHalSerialRxEvent event, void* context) {
    PhoneWifi* app = context;
    if((event & FuriHalSerialRxEventData) == 0) return;
    while(furi_hal_serial_async_rx_available(handle)) {
        uint8_t b = furi_hal_serial_async_rx(handle);
        if(app->rx_len + 1 < RX_CAP) app->rx[app->rx_len++] = b;
    }
}

static void phone_wifi_send(PhoneWifi* app, const char* cmd) {
    app->scanning = true;
    furi_hal_serial_tx(app->serial, (const uint8_t*)cmd, strlen(cmd));
}

static void phone_wifi_parse_ap(PhoneWifi* app, const char* text) {
    if(app->ap_count >= MAX_AP) return;
    const char* body = text + 3;
    const char* bar = strchr(body, '|');
    uint8_t i = app->ap_count;
    if(bar) {
        size_t n = (size_t)(bar - body);
        if(n >= sizeof(app->ssid[0])) n = sizeof(app->ssid[0]) - 1;
        memcpy(app->ssid[i], body, n);
        app->ssid[i][n] = 0;
        char level[12];
        const char* rest = bar + 1;
        const char* bar2 = strchr(rest, '|');
        size_t ln = bar2 ? (size_t)(bar2 - rest) : strlen(rest);
        if(ln >= sizeof(level)) ln = sizeof(level) - 1;
        memcpy(level, rest, ln);
        level[ln] = 0;
        if(bar2) {
            snprintf(app->sec[i], sizeof(app->sec[0]), "%.7s", bar2 + 1);
        } else {
            snprintf(app->sec[i], sizeof(app->sec[0]), "wpa");
        }
        char ssid_copy[33];
        snprintf(ssid_copy, sizeof(ssid_copy), "%s", app->ssid[i]);
        snprintf(app->label[i], sizeof(app->label[0]), "%.12s %.6s", ssid_copy, level);
    } else {
        snprintf(app->ssid[i], sizeof(app->ssid[0]), "%.32s", body);
        char* sp = strrchr(app->ssid[i], ' ');
        if(sp) *sp = 0;
        snprintf(app->sec[i], sizeof(app->sec[0]), "wpa");
        snprintf(app->label[i], sizeof(app->label[0]), "%.21s", body);
    }
    app->ap_count++;
}

static void phone_wifi_handle_line(PhoneWifi* app) {
    const char* text = app->line;
    if(strcmp(text, "SCANBEGIN") == 0) {
        app->collecting = true;
        app->ap_count = 0;
        app->selected = 0;
        snprintf(app->status, sizeof(app->status), "Scanning");
    } else if(strcmp(text, "SCANEND") == 0) {
        app->collecting = false;
        app->scanning = false;
        app->mode = ModeList;
        snprintf(app->status, sizeof(app->status), "%u networks", app->ap_count);
    } else if(app->collecting && strncmp(text, "AP|", 3) == 0) {
        phone_wifi_parse_ap(app, text);
    } else if(strncmp(text, "WIFI ", 5) == 0 || strncmp(text, "ERR", 3) == 0) {
        app->scanning = false;
        app->collecting = false;
        app->mode = ModeList;
        snprintf(app->status, sizeof(app->status), "%.21s", text);
    }
}

static void phone_wifi_take_line(PhoneWifi* app) {
    uint16_t n = app->rx_len;
    uint16_t used = 0;
    for(uint16_t i = 0; i < n; i++) {
        uint8_t b = app->rx[i];
        used = i + 1;
        if(b == '\n') {
            app->line[app->line_len] = 0;
            phone_wifi_handle_line(app);
            app->line_len = 0;
        } else if(b != '\r' && (size_t)app->line_len + 1 < sizeof(app->line)) {
            app->line[app->line_len++] = (char)b;
        }
    }
    if(used) {
        __disable_irq();
        uint16_t left = app->rx_len - used;
        memmove((void*)app->rx, (const void*)(app->rx + used), left);
        app->rx_len = left;
        __enable_irq();
    }
}

static void phone_wifi_draw(Canvas* canvas, void* context) {
    PhoneWifi* app = context;
    canvas_clear(canvas);
    canvas_set_font(canvas, FontPrimary);
    canvas_draw_str(canvas, 2, 10, "Phone WiFi");
    canvas_set_font(canvas, FontSecondary);
    canvas_draw_str(canvas, 70, 10, app->status);
    if(app->mode == ModePass) {
        canvas_draw_str(canvas, 2, 24, app->ssid[app->selected]);
        char shown[22];
        snprintf(shown, sizeof(shown), "Pass %.16s", app->pass);
        canvas_draw_str(canvas, 2, 36, shown);
        char pick[8];
        snprintf(pick, sizeof(pick), "[%c]", glyphs[app->glyph]);
        canvas_draw_str(canvas, 2, 48, pick);
        canvas_draw_str(canvas, 28, 48, "UD char  L del");
        canvas_draw_str(canvas, 2, 60, "OK add  Right join");
        return;
    }
    if(app->ap_count == 0) {
        canvas_draw_str(canvas, 2, 28, app->scanning ? "Waiting for phone" : "OK: scan nearby");
        canvas_draw_str(canvas, 2, 42, "Right: connect");
        return;
    }
    uint8_t first = app->selected > 2 ? app->selected - 2 : 0;
    for(uint8_t row = 0; row < 4 && first + row < app->ap_count; row++) {
        uint8_t i = first + row;
        char line[24];
        snprintf(line, sizeof(line), "%c%s", i == app->selected ? '>' : ' ', app->label[i]);
        canvas_draw_str(canvas, 2, 24 + row * 10, line);
    }
}

static void phone_wifi_input(InputEvent* event, void* context) {
    furi_message_queue_put((FuriMessageQueue*)context, event, 0);
}

static void phone_wifi_connect(PhoneWifi* app) {
    char cmd[128];
    snprintf(cmd, sizeof(cmd), "WIFICONN\t%s\t%s\n", app->ssid[app->selected], app->pass);
    app->mode = ModeBusy;
    snprintf(app->status, sizeof(app->status), "Connecting");
    phone_wifi_send(app, cmd);
}

int32_t phone_wifi_app(void* p) {
    UNUSED(p);
    PhoneWifi* app = malloc(sizeof(PhoneWifi));
    memset(app, 0, sizeof(PhoneWifi));
    snprintf(app->status, sizeof(app->status), "UART");

    app->serial = furi_hal_serial_control_acquire(FuriHalSerialIdLpuart);
    if(!app->serial) {
        snprintf(app->status, sizeof(app->status), "UART busy");
    } else {
        furi_hal_serial_init(app->serial, 115200);
        furi_hal_serial_async_rx_start(app->serial, phone_wifi_rx, app, false);
        snprintf(app->status, sizeof(app->status), "Ready");
    }

    FuriMessageQueue* queue = furi_message_queue_alloc(8, sizeof(InputEvent));
    ViewPort* view = view_port_alloc();
    view_port_draw_callback_set(view, phone_wifi_draw, app);
    view_port_input_callback_set(view, phone_wifi_input, queue);
    Gui* gui = furi_record_open(RECORD_GUI);
    gui_add_view_port(gui, view, GuiLayerFullscreen);

    InputEvent event;
    bool running = true;
    while(running) {
        phone_wifi_take_line(app);
        if(furi_message_queue_get(queue, &event, 100) == FuriStatusOk &&
           (event.type == InputTypeShort || event.type == InputTypeRepeat)) {
            if(app->mode == ModePass) {
                if(event.key == InputKeyBack) {
                    app->mode = ModeList;
                    app->scanning = false;
                } else if(event.key == InputKeyUp) {
                    app->glyph = (uint8_t)((app->glyph + 1) % (sizeof(glyphs) - 1));
                } else if(event.key == InputKeyDown) {
                    app->glyph = app->glyph == 0 ? (uint8_t)(sizeof(glyphs) - 2) : (uint8_t)(app->glyph - 1);
                } else if(event.key == InputKeyLeft && app->pass_len > 0) {
                    app->pass[--app->pass_len] = 0;
                } else if(event.key == InputKeyOk && app->pass_len < PASS_MAX) {
                    app->pass[app->pass_len++] = glyphs[app->glyph];
                    app->pass[app->pass_len] = 0;
                } else if(event.key == InputKeyRight && app->serial) {
                    phone_wifi_connect(app);
                }
            } else if(event.type == InputTypeShort) {
                if(event.key == InputKeyBack) running = false;
                else if(event.key == InputKeyOk && app->serial && !app->scanning)
                    phone_wifi_send(app, "SCAN\n");
                else if(event.key == InputKeyDown && app->selected + 1 < app->ap_count)
                    app->selected++;
                else if(event.key == InputKeyUp && app->selected > 0)
                    app->selected--;
                else if(event.key == InputKeyRight && app->serial && !app->scanning && app->ap_count) {
                    if(strcmp(app->sec[app->selected], "open") == 0) {
                        app->pass[0] = 0;
                        app->pass_len = 0;
                        phone_wifi_connect(app);
                    } else {
                        app->mode = ModePass;
                        app->pass[0] = 0;
                        app->pass_len = 0;
                        app->glyph = 0;
                        snprintf(app->status, sizeof(app->status), "Password");
                    }
                }
            }
        }
        view_port_update(view);
    }

    if(app->serial) {
        furi_hal_serial_async_rx_stop(app->serial);
        furi_hal_serial_deinit(app->serial);
        furi_hal_serial_control_release(app->serial);
    }
    gui_remove_view_port(gui, view);
    furi_record_close(RECORD_GUI);
    view_port_free(view);
    furi_message_queue_free(queue);
    free(app);
    return 0;
}
