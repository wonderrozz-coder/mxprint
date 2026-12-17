"""Подключение к MX11 через уже известное BlueZ устройство.

Bleak 3.1 ищет устройство по адресу только через рекламу. Если MX11 уже
подключён через системный Bluetooth (или просто известен BlueZ), он перестаёт
рекламироваться, и обычный BleakClient(address) падает с «device not found».
Здесь сначала находим D-Bus путь устройства в BlueZ и передаём его Bleak
напрямую — это работает и для уже подключённого принтера.
"""
from __future__ import annotations

from typing import Optional

from mx11 import errors
from mx11.transport import (
    BleakTransport,
    DEFAULT_CONNECT_TIMEOUT_S,
    TX_CHARACTERISTIC_UUID,
)


async def _find_bluez_device(address: str) -> Optional["BLEDevice"]:
    from bleak.backends.device import BLEDevice
    from bleak.backends.bluezdbus.manager import get_global_bluez_manager

    manager = await get_global_bluez_manager()
    wanted = address.upper()
    for path, props in manager._iter_device_props():
        if str(props.get("Address", "")).upper() == wanted:
            return BLEDevice(
                address=props.get("Address", address),
                name=props.get("Name") or props.get("Alias"),
                details={"path": path, "props": props},
            )
    return None


class GattTransport(BleakTransport):
    """BleakTransport, который умеет подключаться к устройству из BlueZ."""

    async def connect(self) -> None:
        from bleak import BleakClient

        address = self._address
        if address is None:
            # Поиск по имени — обычный путь через рекламу.
            await super().connect()
            return

        try:
            device = await _find_bluez_device(address)
        except Exception:
            device = None

        if device is None:
            # Устройство ещё ни разу не видели в BlueZ — ищем по рекламе.
            await super().connect()
            return

        client = BleakClient(device, timeout=self._timeout)
        try:
            await client.connect()
        except Exception as exc:  # bleak raises varied exception types
            raise errors.ConnectionTimeoutError(
                f"Could not connect to {address}: {exc}"
            ) from exc

        if client.services.get_characteristic(TX_CHARACTERISTIC_UUID) is None:
            await client.disconnect()
            raise errors.CharacteristicNotFoundError(
                f"Characteristic {TX_CHARACTERISTIC_UUID} not found on {address}"
            )

        self._client = client
