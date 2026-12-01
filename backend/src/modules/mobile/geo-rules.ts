/** Regras de cerca compartilhadas pela área de casa e pelas áreas de perigo (iguais às do app). */

/** Margem extra (m) para considerar que saiu: evita alertas repetidos com o GPS oscilando na borda. */
export const EXIT_HYSTERESIS_M = 15;

/** Leituras com precisão pior que isso não mudam o estado dentro/fora. */
export const MAX_ACCURACY_FOR_GEOFENCE_M = 100;

/**
 * Novo estado "dentro" de um círculo: entra com distância <= raio, sai com distância > raio + margem.
 * Na faixa intermediária (ou com GPS impreciso) mantém o estado anterior.
 */
export function nextInsideState(
  previous: boolean | null,
  distanceM: number,
  radiusM: number,
  accuracyM: number | undefined
): boolean | null {
  if (accuracyM !== undefined && accuracyM > MAX_ACCURACY_FOR_GEOFENCE_M) return previous;
  if (distanceM <= radiusM) return true;
  if (distanceM > radiusM + EXIT_HYSTERESIS_M) return false;
  return previous;
}
