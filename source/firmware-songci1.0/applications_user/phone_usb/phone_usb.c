#include <furi.h>
#include <gui/gui.h>
#include <input/input.h>
#include <furi_hal_serial.h>
#include <furi_hal_serial_control.h>
#include <string.h>
#include <stdio.h>

#define RX_CAP 768
#define MAX_DEV 8

typedef struct {
    FuriHalSerialHandle* serial;
    volatile uint8_t rx[RX_CAP];
    volatile uint16_t rx_len;
    char line[192];
    uint16_t line_len;
    char rows[MAX_DEV][22];
    uint8_t count;
    uint8_t selected;
    bool busy;
    bool collecting;
    char status[22];
    char detail[42];
} PhoneUsb;

static void phone_usb_rx(FuriHalSerialHandle* handle, FuriHalSerialRxEvent event, void* context) {
    PhoneUsb* app = context;
    if((event & FuriHalSerialRxEventData) == 0) return;
    while(furi_hal_serial_async_rx_available(handle)) {
        uint8_t b = furi_hal_serial_async_rx(handle);
        if(app->rx_len + 1 < RX_CAP) app->rx[app->rx_len++] = b;
    }
}

static void phone_usb_send(PhoneUsb* app, const char* cmd) {
    app->busy = true;
    furi_hal_serial_tx(app->serial, (const uint8_t*)cmd, strlen(cmd));
}

static void phone_usb_handle(PhoneUsb* app) {
    const char* text = app->line;
    if(strcmp(text, "USBBEGIN") == 0) {
        app->collecting = true;
        app->count = 0;
        app->selected = 0;
        snprintf(app->status, sizeof(app->status), "Scanning");
    } else if(strcmp(text, "USBEND") == 0) {
        app->collecting = false;
        app->busy = false;
        snprintf(app->status, sizeof(app->status), "%u devices", app->count);
    } else if(app->collecting && strncmp(text, "USB|", 4) == 0 && app->count < MAX_DEV) {
        snprintf(app->rows[app->count], sizeof(app->rows[0]), "%.21s", text + 4);
        app->count++;
    } else if(strncmp(text, "USBINFO ", 8) == 0) {
        app->busy = false;
        snprintf(app->detail, sizeof(app->detail), "%.41s", text + 8);
        snprintf(app->status, sizeof(app->status), "Open");
    } else if(strncmp(text, "USBREAD ", 8) == 0) {
        app->busy = false;
        snprintf(app->detail, sizeof(app->detail), "%.41s", text + 8);
        snprintf(app->status, sizeof(app->status), "Read");
    } else if(strncmp(text, "USBWRITE ", 9) == 0) {
        app->busy = false;
        snprintf(app->detail, sizeof(app->detail), "%.41s", text);
        snprintf(app->status, sizeof(app->status), "Write");
    } else if(strncmp(text, "USBDISK ", 8) == 0) {
        app->busy = false;
        snprintf(app->detail, sizeof(app->detail), "%.41s", text + 8);
        snprintf(app->status, sizeof(app->status), "Disk");
    } else if(strcmp(text, "USBPERM OK") == 0) {
        app->busy = false;
        snprintf(app->status, sizeof(app->status), "Allowed");
        snprintf(app->detail, sizeof(app->detail), "Right: open again");
    } else if(strcmp(text, "USBPERM DENY") == 0) {
        app->busy = false;
        snprintf(app->status, sizeof(app->status), "Denied");
    } else if(strncmp(text, "ERR", 3) == 0) {
        app->busy = false;
        app->collecting = false;
        snprintf(app->status, sizeof(app->status), "%.21s", text);
    }
}

static void phone_usb_take(PhoneUsb* app) {
    uint16_t n = app->rx_len;
    uint16_t used = 0;
    for(uint16_t i = 0; i < n; i++) {
        uint8_t b = app->rx[i];
        used = i + 1;
        if(b == '\n') {
            app->line[app->line_len] = 0;
            phone_usb_handle(app);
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

static void phone_usb_draw(Canvas* canvas, void* context) {
    PhoneUsb* app = context;
    canvas_clear(canvas);
    canvas_set_font(canvas, FontPrimary);
    canvas_draw_str(canvas, 2, 10, "Phone USB");
    canvas_set_font(canvas, FontSecondary);
    canvas_draw_str(canvas, 70, 10, app->status);
    if(app->detail[0]) {
        canvas_draw_str(canvas, 2, 22, app->detail);
        if(strlen(app->detail) > 21) canvas_draw_str(canvas, 2, 32, app->detail + 21);
    }
    if(app->count == 0) {
        canvas_draw_str(canvas, 2, 46, app->busy ? "Waiting for phone" : "OK: list USB host");
        canvas_draw_str(canvas, 2, 58, "Right open, hold Up disk");
        return;
    }
    uint8_t first = app->selected > 1 ? app->selected - 1 : 0;
    uint8_t base = app->detail[0] ? 42 : 24;
    for(uint8_t row = 0; row < 3 && first + row < app->count; row++) {
        uint8_t i = first + row;
        char line[24];
        snprintf(line, sizeof(line), "%c%s", i == app->selected ? '>' : ' ', app->rows[i]);
        canvas_draw_str(canvas, 2, base + row * 8, line);
    }
}

static void phone_usb_input(InputEvent* event, void* context) {
    furi_message_queue_put((FuriMessageQueue*)context, event, 0);
}

int32_t phone_usb_app(void* p) {
    UNUSED(p);
    PhoneUsb* app = malloc(sizeof(PhoneUsb));
    memset(app, 0, sizeof(PhoneUsb));
    snprintf(app->status, sizeof(app->status), "UART");

    app->serial = furi_hal_serial_control_acquire(FuriHalSerialIdLpuart);
    if(app->serial) {
        furi_hal_serial_init(app->serial, 115200);
        furi_hal_serial_async_rx_start(app->serial, phone_usb_rx, app, false);
        snprintf(app->status, sizeof(app->status), "Ready");
    } else {
        snprintf(app->status, sizeof(app->status), "UART busy");
    }

    FuriMessageQueue* queue = furi_message_queue_alloc(8, sizeof(InputEvent));
    ViewPort* view = view_port_alloc();
    view_port_draw_callback_set(view, phone_usb_draw, app);
    view_port_input_callback_set(view, phone_usb_input, queue);
    Gui* gui = furi_record_open(RECORD_GUI);
    gui_add_view_port(gui, view, GuiLayerFullscreen);

    InputEvent event;
    bool running = true;
    while(running) {
        phone_usb_take(app);
        if(furi_message_queue_get(queue, &event, 100) == FuriStatusOk && event.type == InputTypeShort) {
            if(event.key == InputKeyBack) running = false;
            else if(event.key == InputKeyOk && app->serial && !app->busy) {
                app->detail[0] = 0;
                phone_usb_send(app, "USBHOST\n");
            } else if(event.key == InputKeyDown && app->selected + 1 < app->count) app->selected++;
            else if(event.key == InputKeyUp && app->selected > 0) app->selected--;
            else if(event.key == InputKeyRight && app->serial && !app->busy && app->count) {
                char cmd[32];
                snprintf(cmd, sizeof(cmd), "USBINFO %u\n", app->selected);
                phone_usb_send(app, cmd);
            } else if(event.key == InputKeyLeft && app->serial && !app->busy && app->count) {
                char cmd[32];
                snprintf(cmd, sizeof(cmd), "USBREAD %u\n", app->selected);
                phone_usb_send(app, cmd);
            }
        } else if(event.type == InputTypeLong && event.key == InputKeyUp && app->serial && !app->busy && app->count) {
            char cmd[32];
            snprintf(cmd, sizeof(cmd), "USBDISK %u\n", app->selected);
            phone_usb_send(app, cmd);
        } else if(event.type == InputTypeLong && event.key == InputKeyOk && app->serial && !app->busy && app->count) {
            char cmd[40];
            snprintf(cmd, sizeof(cmd), "USBWRITE %u ping\n", app->selected);
            phone_usb_send(app, cmd);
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
