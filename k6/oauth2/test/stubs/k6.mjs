// Fake clock shared by the tests: sleep() only advances it.
export const clock = { now: 1_000_000, sleeps: [] };

Date.now = () => clock.now;

export function sleep(seconds) {
  clock.sleeps.push(seconds);
  clock.now += seconds * 1000;
}
