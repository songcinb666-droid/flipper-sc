#include <furi.h>
#include <gui/gui.h>
#include <input/input.h>
#include <furi_hal_serial.h>
#include <furi_hal_serial_control.h>
#include <string.h>
#include <stdio.h>

#define RX_CAP 2048
#define MAX_DEV 10
#define PIN_MAX 16

typedef enum {
    ModeList,
    ModePin,
    ModeConfirm,
} BtMode;

typedef struct {
    FuriHalSerialHandle* serial;
    volatile uint8_t rx[RX_CAP];
    volatile uint16_t rx_len;
    char line[192];
    uint16_t line_len;
    char names[MAX_DEV][18];
    char addrs[MAX_DEV][18];
    uint8_t count;
    uint8_t selected;
    bool busy;
    bool collecting;
    BtMode mode;
    char pin[PIN_MAX + 1];
    uint8_t pin_len;
    uint8_t glyph;
    char prompt[22];
    char status[22];
} PhoneBt;

static const char glyphs[] = "0123456789";

static void phone_bt_rx(FuriHalSerialHandle* handle, FuriHalSerialRxEvent event, void* context) {
    PhoneBt* app = context;
    if((event & FuriHalSerialRxEventData) == 0) return;
    while(furi_hal_serial_async_rx_available(handle)) {
        uint8_t b = furi_hal_serial_async_rx(handle);
        if(app->rx_len + 1 < RX_CAP) app->rx[app->rx_len++] = b;
    }
}

static void phone_bt_send(PhoneBt* app, const char* cmd) {
    app->busy = true;
    furi_hal_serial_tx(app->serial, (const uint8_t*)cmd, strlen(cmd));
}

static void phone_bt_handle_line(PhoneBt* app) {
    const char* text = app->line;
    if(strcmp(text, "BTBEGIN") == 0) {
        app->collecting = true;
        app->count = 0;
        app->selected = 0;
        snprintf(app->status, sizeof(app->status), "Scanning");
    } else if(strcmp(text, "BTEND") == 0) {
        app->collecting = false;
        app->busy = false;
        app->mode = ModeList;
        snprintf(app->status, sizeof(app->status), "%u devices", app->count);
    } else if(app->collecting && strncmp(text, "DEV|", 4) == 0 && app->count < MAX_DEV) {
        const char* name = text + 4;
        const char* bar = strchr(name, '|');
        if(bar) {
            size_t n = (size_t)(bar - name);
            if(n >= sizeof(app->names[0])) n = sizeof(app->names[0]) - 1;
            memcpy(app->names[app->count], name, n);
            app->names[app->count][n] = 0;
            snprintf(app->addrs[app->count], sizeof(app->addrs[0]), "%.17s", bar + 1);
            app->count++;
        }
    } else if(strncmp(text, "PINREQ ", 7) == 0) {
        app->busy = false;
        app->pin[0] = 0;
        app->pin_len = 0;
        app->glyph = 0;
        snprintf(app->prompt, sizeof(app->prompt), "%.21s", text + 7);
        if(strncmp(text + 7, "CONFIRM", 7) == 0 || strncmp(text + 7, "SHOW", 4) == 0) {
            app->mode = ModeConfirm;
        } else {
            app->mode = ModePin;
        }
        snprintf(app->status, sizeof(app->status), "PIN");
    } else if(strcmp(text, "PAIR WAIT") == 0) {
        snprintf(app->status, sizeof(app->status), "Pairing");
    } else if(strncmp(text, "PAIR ", 5) == 0 || strncmp(text, "CONN ", 5) == 0 ||
              strncmp(text, "ERR", 3) == 0 || strncmp(text, "PIN ", 4) == 0) {
        app->busy = false;
        if(strncmp(text, "PIN ", 4) != 0) app->mode = ModeList;
        snprintf(app->status, sizeof(app->status), "%.21s", text);
    }
}

static void phone_bt_take_line(PhoneBt* app) {
    uint16_t n = app->rx_len;
    uint16_t used = 0;
    for(uint16_t i = 0; i < n; i++) {
        uint8_t b = app->rx[i];
        used = i + 1;
        if(b == '\n') {
            app->line[app->line_len] = 0;
            phone_bt_handle_line(app);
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

static void phone_bt_draw(Canvas* canvas, void* context) {
    PhoneBt* app = context;
    canvas_clear(canvas);
    canvas_set_font(canvas, FontPrimary);
    canvas_draw_str(canvas, 2, 10, "Phone BT");
    canvas_set_font(canvas, FontSecondary);
    canvas_draw_str(canvas, 62, 10, app->status);
    if(app->mode == ModePin) {
        canvas_draw_str(canvas, 2, 26, "Enter pair PIN");
        canvas_draw_str(canvas, 2, 40, app->pin);
        char pick[8];
        snprintf(pick, sizeof(pick), "[%c]", glyphs[app->glyph]);
        canvas_draw_str(canvas, 2, 54, pick);
        canvas_draw_str(canvas, 28, 54, "OK add Right send");
        return;
    }
    if(app->mode == ModeConfirm) {
        canvas_draw_str(canvas, 2, 26, app->prompt);
        canvas_draw_str(canvas, 2, 42, "OK confirm pair");
        canvas_draw_str(canvas, 2, 56, "Back cancel");
        return;
    }
    if(app->count == 0) {
        canvas_draw_str(canvas, 2, 28, app->busy ? "Waiting for phone" : "OK: scan devices");
        canvas_draw_str(canvas, 2, 42, "Right pair  Left connect");
        return;
    }
    uint8_t first = app->selected > 2 ? app->selected - 2 : 0;
    for(uint8_t row = 0; row < 4 && first + row < app->count; row++) {
        uint8_t i = first + row;
        char line[24];
        snprintf(line, sizeof(line), "%c%s", i == app->selected ? '>' : ' ', app->names[i]);
        canvas_draw_str(canvas, 2, 24 + row * 10, line);
    }
}

static void phone_bt_input(InputEvent* event, void* context) {
    furi_message_queue_put((FuriMessageQueue*)context, event, 0);
}

int32_t phone_bt_app(void* p) {
    UNUSED(p);
    PhoneBt* app = malloc(sizeof(PhoneBt));
    memset(app, 0, sizeof(PhoneBt));
    snprintf(app->status, sizeof(app->status), "UART");

    app->serial = furi_hal_serial_control_acquire(FuriHalSerialIdLpuart);
    if(!app->serial) {
        snprintf(app->status, sizeof(app->status), "UART busy");
    } else {
        furi_hal_serial_init(app->serial, 115200);
        furi_hal_serial_async_rx_start(app->serial, phone_bt_rx, app, false);
        snprintf(app->status, sizeof(app->status), "Ready");
    }

    FuriMessageQueue* queue = furi_message_queue_alloc(8, sizeof(InputEvent));
    ViewPort* view = view_port_alloc();
    view_port_draw_callback_set(view, phone_bt_draw, app);
    view_port_input_callback_set(view, phone_bt_input, queue);
    Gui* gui = furi_record_open(RECORD_GUI);
    gui_add_view_port(gui, view, GuiLayerFullscreen);

    InputEvent event;
    bool running = true;
    while(running) {
        phone_bt_take_line(app);
        if(furi_message_queue_get(queue, &event, 100) == FuriStatusOk &&
           (event.type == InputTypeShort || event.type == InputTypeRepeat)) {
            if(app->mode == ModePin) {
                if(event.key == InputKeyBack) {
                    app->mode = ModeList;
                    phone_bt_send(app, "BTPIN CANCEL\n");
                } else if(event.key == InputKeyUp) {
                    app->glyph = (uint8_t)((app->glyph + 1) % 10);
                } else if(event.key == InputKeyDown) {
                    app->glyph = app->glyph == 0 ? 9 : (uint8_t)(app->glyph - 1);
                } else if(event.key == InputKeyLeft && app->pin_len > 0) {
                    app->pin[--app->pin_len] = 0;
                } else if(event.key == InputKeyOk && app->pin_len < PIN_MAX) {
                    app->pin[app->pin_len++] = glyphs[app->glyph];
                    app->pin[app->pin_len] = 0;
                } else if(event.key == InputKeyRight && app->serial && app->pin_len) {
                    char cmd[32];
                    snprintf(cmd, sizeof(cmd), "BTPIN %s\n", app->pin);
                    app->mode = ModeList;
                    phone_bt_send(app, cmd);
                }
            } else if(app->mode == ModeConfirm) {
                if(event.key == InputKeyBack) {
                    app->mode = ModeList;
                    phone_bt_send(app, "BTPIN NO\n");
                } else if(event.key == InputKeyOk && app->serial) {
                    app->mode = ModeList;
                    phone_bt_send(app, "BTPIN YES\n");
                }
            } else if(event.type == InputTypeShort) {
                if(event.key == InputKeyBack) running = false;
                else if(event.key == InputKeyOk && app->serial && !app->busy)
                    phone_bt_send(app, "BTSCAN\n");
                else if(event.key == InputKeyDown && app->selected + 1 < app->count)
                    app->selected++;
                else if(event.key == InputKeyUp && app->selected > 0)
                    app->selected--;
                else if(event.key == InputKeyRight && app->serial && !app->busy && app->count) {
                    char cmd[32];
                    snprintf(cmd, sizeof(cmd), "BTPAIR %s\n", app->addrs[app->selected]);
                    phone_bt_send(app, cmd);
                } else if(event.key == InputKeyLeft && app->serial && !app->busy && app->count) {
                    char cmd[32];
                    snprintf(cmd, sizeof(cmd), "BTCONN %s\n", app->addrs[app->selected]);
                    phone_bt_send(app, cmd);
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
