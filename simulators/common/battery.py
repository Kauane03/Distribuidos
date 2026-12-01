import random

class BatterySimulator:
    """
    Simula a bateria de um dispositivo em milivolts (mV).
    Típica bateria LiPo / Li-ion / Alcalina com operação entre 1750mV (0%) e 2750mV (100%).

    A bateria segue um ciclo realista: descarrega aos poucos e, ao chegar num nível baixo
    (entre 10% e 25%, sorteado a cada ciclo), o dono "coloca no carregador" e ela recarrega
    até ~100%. Antes ela só descarregava e, depois de ~1h30 rodando, todos os pets ficavam
    em 0% para sempre (e disparavam alerta de bateria fraca a cada leitura).
    """
    def __init__(self, initial_percent: float = 95.0, drain_rate: float = 0.05,
                 charge_rate: float = 4.0):
        self.vmin = 1750
        self.vmax = 2750
        # Inicializa o valor em mV a partir da porcentagem
        self.current_mv = self.vmin + (initial_percent / 100.0) * (self.vmax - self.vmin)
        self.drain_rate = drain_rate    # mV por passo (consumo base)
        self.charge_rate = charge_rate  # mV por passo quando está carregando
        self.charging = False
        self._recharge_at = self._draw_recharge_threshold()

    def _draw_recharge_threshold(self) -> float:
        return random.uniform(10.0, 25.0)

    def discharge(self) -> int:
        """Simula um ciclo de consumo (ou recarga) e retorna o valor atual em mV."""
        if self.charging:
            self.current_mv = min(self.vmax, self.current_mv + self.charge_rate + random.uniform(0.0, 2.0))
            if self.percentage >= random.uniform(97.0, 100.0):
                self.charging = False
                self._recharge_at = self._draw_recharge_threshold()
        else:
            # Consumo variável (pequena oscilação térmica/transmissão de rádio)
            drain = self.drain_rate + random.uniform(0.02, 0.2)
            self.current_mv = max(self.vmin, self.current_mv - drain)
            if self.percentage <= self._recharge_at:
                self.charging = True
        return int(round(self.current_mv))

    @property
    def percentage(self) -> float:
        """Calcula porcentagem de 0 a 100."""
        pct = ((self.current_mv - self.vmin) / (self.vmax - self.vmin)) * 100.0
        return round(max(0.0, min(100.0, pct)), 1)
