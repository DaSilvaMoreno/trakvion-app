// Bluetooth MIDI no Mac pelo CoreBluetooth. Busca: anúncios BLE mais os aparelhos MIDI já ligados ao
// sistema (Configuração de Áudio e MIDI > Bluetooth). Conexão: a sequência do Android (serviço MIDI,
// ler o canal, ligar as notificações; se recusar, espera o pareamento que o macOS pede e tenta de
// novo). Tudo roda na fila própria do CBCentralManager; o app precisa da chave
// NSBluetoothAlwaysUsageDescription no Info.plist (build.gradle.kts).

#import <CoreBluetooth/CoreBluetooth.h>
#import <Foundation/Foundation.h>

#include "ble_midi.h"

static blemidi::Callbacks g_callbacks{};

static void emitState(int state, const char* detail) {
    if (g_callbacks.state) g_callbacks.state(state, detail);
}

@interface BleMidiCentral : NSObject <CBCentralManagerDelegate, CBPeripheralDelegate>
- (void)startScan;
- (void)stopScan;
- (void)connect:(NSString*)identifier;
- (void)disconnect;
@end

@implementation BleMidiCentral {
    dispatch_queue_t _queue;
    CBCentralManager* _central;
    CBUUID* _midiService;
    CBUUID* _midiCharacteristic;
    NSMutableDictionary<NSUUID*, CBPeripheral*>* _known;
    BOOL _wantScan;
    NSString* _wantConnect;
    CBPeripheral* _peripheral;
    CBCharacteristic* _channel;
    BOOL _ready;
    BOOL _notifyRetried;
    NSUInteger _generation;
}

- (instancetype)init {
    if ((self = [super init])) {
        _queue = dispatch_queue_create("com.matheus.blemidi", DISPATCH_QUEUE_SERIAL);
        _midiService = [CBUUID UUIDWithString:@"03B80E5A-EDE8-4B33-A751-6CE34EC4C700"];
        _midiCharacteristic = [CBUUID UUIDWithString:@"7772E5DB-3868-4112-A1A9-F2669D106BF3"];
        _known = [NSMutableDictionary dictionary];
    }
    return self;
}

// Criado só no primeiro uso: é aí que o macOS pergunta se o app pode usar o Bluetooth.
- (void)ensureCentral {
    if (_central) return;
    _central = [[CBCentralManager alloc] initWithDelegate:self
                                                    queue:_queue
                                                  options:@{CBCentralManagerOptionShowPowerAlertKey : @NO}];
}

// "" se pronto; "wait" enquanto o estado é desconhecido; senão o motivo.
- (const char*)problem {
    switch (_central.state) {
        case CBManagerStatePoweredOn: return "";
        case CBManagerStatePoweredOff: return "off";
        case CBManagerStateUnauthorized: return "denied";
        case CBManagerStateUnsupported: return "noadapter";
        default: return "wait";
    }
}

- (void)startScan {
    dispatch_async(_queue, ^{
        [self ensureCentral];
        self->_wantScan = YES;
        [self applyState];
    });
}

- (void)stopScan {
    dispatch_async(_queue, ^{
        self->_wantScan = NO;
        if (self->_central.state == CBManagerStatePoweredOn) [self->_central stopScan];
    });
}

- (void)connect:(NSString*)identifier {
    dispatch_async(_queue, ^{
        [self ensureCentral];
        [self teardown:YES];
        self->_generation++;
        self->_wantConnect = identifier;
        [self applyState];
    });
}

- (void)disconnect {
    dispatch_async(_queue, ^{
        self->_generation++;
        self->_wantConnect = nil;
        [self teardown:YES];
    });
}

// Faz o que estava esperando o Bluetooth ficar pronto (ou avisa por que não dá).
- (void)applyState {
    const char* problem = [self problem];
    if (strcmp(problem, "wait") == 0) return;
    if (_wantScan) {
        if (*problem) {
            _wantScan = NO;
            emitState(blemidi::kScanStopped, problem);
        } else {
            [self beginScan];
        }
    }
    if (_wantConnect) {
        NSString* target = _wantConnect;
        _wantConnect = nil;
        if (*problem) emitState(blemidi::kFailed, problem);
        else [self beginConnect:target];
    }
    if (*problem && _peripheral) {
        BOOL wasReady = _ready;
        [self teardown:NO];
        emitState(wasReady ? blemidi::kDisconnected : blemidi::kFailed, wasReady ? "" : problem);
    }
}

- (void)beginScan {
    for (CBPeripheral* p in [_central retrieveConnectedPeripheralsWithServices:@[ _midiService ]]) {
        _known[p.identifier] = p;
        [self report:p name:p.name flags:blemidi::kFlagMidiService | blemidi::kFlagPaired rssi:0];
    }
    [_central scanForPeripheralsWithServices:nil options:@{CBCentralManagerScanOptionAllowDuplicatesKey : @YES}];
}

- (void)report:(CBPeripheral*)peripheral name:(NSString*)name flags:(int)flags rssi:(int)rssi {
    if (g_callbacks.device)
        g_callbacks.device(peripheral.identifier.UUIDString.UTF8String, (name ?: @"").UTF8String, flags, rssi);
}

- (void)beginConnect:(NSString*)identifier {
    NSUUID* uuid = [[NSUUID alloc] initWithUUIDString:identifier];
    CBPeripheral* peripheral = uuid ? (_known[uuid] ?: [_central retrievePeripheralsWithIdentifiers:@[ uuid ]].firstObject) : nil;
    if (!peripheral) {
        emitState(blemidi::kFailed, "unreachable");
        return;
    }
    _peripheral = peripheral;
    _peripheral.delegate = self;
    _ready = NO;
    _notifyRetried = NO;
    emitState(blemidi::kConnecting, "");
    [_central connectPeripheral:peripheral options:nil];

    // O CoreBluetooth espera para sempre: sem resposta em 20 s, desiste.
    NSUInteger generation = _generation;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 20 * NSEC_PER_SEC), _queue, ^{
        if (generation != self->_generation || self->_ready || !self->_peripheral) return;
        BOOL connected = self->_peripheral.state == CBPeripheralStateConnected;
        [self teardown:YES];
        emitState(blemidi::kFailed, connected ? "refused" : "unreachable");
    });
}

// Solta o aparelho; cancel: também pede ao sistema para desconectar.
- (void)teardown:(BOOL)cancel {
    CBPeripheral* peripheral = _peripheral;
    if (!peripheral) return;
    if (cancel && _central.state == CBManagerStatePoweredOn) {
        if (_channel && _channel.isNotifying) [peripheral setNotifyValue:NO forCharacteristic:_channel];
        [_central cancelPeripheralConnection:peripheral];
    }
    peripheral.delegate = nil;
    _peripheral = nil;
    _channel = nil;
    _ready = NO;
}

- (void)fail:(const char*)detail {
    [self teardown:YES];
    emitState(blemidi::kFailed, detail);
}

#pragma mark - CBCentralManagerDelegate

- (void)centralManagerDidUpdateState:(CBCentralManager*)central {
    [self applyState];
}

- (void)centralManager:(CBCentralManager*)central
    didDiscoverPeripheral:(CBPeripheral*)peripheral
        advertisementData:(NSDictionary<NSString*, id>*)advertisementData
                     RSSI:(NSNumber*)RSSI {
    if (!_wantScan) return;
    _known[peripheral.identifier] = peripheral;
    NSString* name = advertisementData[CBAdvertisementDataLocalNameKey] ?: peripheral.name;
    NSArray<CBUUID*>* services = advertisementData[CBAdvertisementDataServiceUUIDsKey];
    int flags = [services containsObject:_midiService] ? blemidi::kFlagMidiService : 0;
    [self report:peripheral name:name flags:flags rssi:RSSI.intValue];
}

- (void)centralManager:(CBCentralManager*)central didConnectPeripheral:(CBPeripheral*)peripheral {
    if (peripheral != _peripheral) return;
    [peripheral discoverServices:@[ _midiService ]];
}

- (void)centralManager:(CBCentralManager*)central didFailToConnectPeripheral:(CBPeripheral*)peripheral error:(NSError*)error {
    if (peripheral != _peripheral) return;
    [self fail:"unreachable"];
}

- (void)centralManager:(CBCentralManager*)central didDisconnectPeripheral:(CBPeripheral*)peripheral error:(NSError*)error {
    if (peripheral != _peripheral) return;
    BOOL wasReady = _ready;
    [self teardown:NO];
    emitState(wasReady ? blemidi::kDisconnected : blemidi::kFailed, wasReady ? "" : "unreachable");
}

#pragma mark - CBPeripheralDelegate

- (void)peripheral:(CBPeripheral*)peripheral didDiscoverServices:(NSError*)error {
    if (peripheral != _peripheral) return;
    for (CBService* service in peripheral.services) {
        if ([service.UUID isEqual:_midiService]) {
            [peripheral discoverCharacteristics:@[ _midiCharacteristic ] forService:service];
            return;
        }
    }
    [self fail:"noservice"];
}

- (void)peripheral:(CBPeripheral*)peripheral didDiscoverCharacteristicsForService:(CBService*)service error:(NSError*)error {
    if (peripheral != _peripheral) return;
    for (CBCharacteristic* characteristic in service.characteristics) {
        if ([characteristic.UUID isEqual:_midiCharacteristic]) {
            _channel = characteristic;
            // Ler o canal antes (alguns teclados só mandam notas depois de uma leitura)
            if (characteristic.properties & CBCharacteristicPropertyRead) [peripheral readValueForCharacteristic:characteristic];
            [peripheral setNotifyValue:YES forCharacteristic:characteristic];
            return;
        }
    }
    [self fail:"noservice"];
}

- (void)peripheral:(CBPeripheral*)peripheral
    didUpdateNotificationStateForCharacteristic:(CBCharacteristic*)characteristic
                                          error:(NSError*)error {
    if (peripheral != _peripheral || characteristic != _channel) return;
    if (!error && characteristic.isNotifying) {
        if (!_ready) {
            _ready = YES;
            emitState(blemidi::kReady, "");
        }
        return;
    }
    if (_notifyRetried) {
        [self fail:"refused"];
        return;
    }
    // Recusa por falta de pareamento: o macOS mostra o pedido; tenta de novo depois.
    _notifyRetried = YES;
    emitState(blemidi::kConnecting, "pairing");
    NSUInteger generation = _generation;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 4 * NSEC_PER_SEC), _queue, ^{
        if (generation != self->_generation || peripheral != self->_peripheral) return;
        [peripheral setNotifyValue:YES forCharacteristic:characteristic];
    });
}

- (void)peripheral:(CBPeripheral*)peripheral didUpdateValueForCharacteristic:(CBCharacteristic*)characteristic error:(NSError*)error {
    if (peripheral != _peripheral || characteristic != _channel || !_ready || error || !g_callbacks.packet) return;
    NSData* value = characteristic.value;
    if (value.length > 0) g_callbacks.packet(static_cast<const uint8_t*>(value.bytes), static_cast<int>(value.length));
}

@end

static BleMidiCentral* central() {
    static BleMidiCentral* instance = [[BleMidiCentral alloc] init];
    return instance;
}

namespace blemidi {

bool init(const Callbacks& callbacks) {
    g_callbacks = callbacks;
    return true;
}

void startScan() {
    @autoreleasepool { [central() startScan]; }
}

void stopScan() {
    @autoreleasepool { [central() stopScan]; }
}

void connect(const char* id) {
    @autoreleasepool { [central() connect:[NSString stringWithUTF8String:id ? id : ""]]; }
}

void disconnect() {
    @autoreleasepool { [central() disconnect]; }
}

} // namespace blemidi
