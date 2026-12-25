//! Byte queue that starts small and grows to its limit: a quiet connection costs a few KB, a download gets the whole buffer.

pub struct Ring {
    b: Vec<u8>,
    head: usize,
    len: usize,
    max: usize,
}

impl Ring {
    pub fn new(max: usize) -> Ring {
        assert!(max.is_power_of_two());
        Ring { b: Vec::new(), head: 0, len: 0, max }
    }

    pub fn len(&self) -> usize {
        self.len
    }

    pub fn is_empty(&self) -> bool {
        self.len == 0
    }

    pub fn free(&self) -> usize {
        self.max - self.len
    }

    fn grow(&mut self, need: usize) {
        if need <= self.b.len() {
            return;
        }
        let mut n = vec![0u8; need.next_power_of_two().max(4096)];
        let (x, y) = self.get(0, self.len);
        n[..x.len()].copy_from_slice(x);
        n[x.len()..x.len() + y.len()].copy_from_slice(y);
        self.b = n;
        self.head = 0;
    }

    /// Appends `n` bytes written by `fill(offset, slice)`; the caller checked `free()`.
    pub fn push_with(&mut self, n: usize, mut fill: impl FnMut(usize, &mut [u8])) {
        debug_assert!(n <= self.free());
        if n == 0 {
            return;
        }
        self.grow(self.len + n);
        let cap = self.b.len();
        let at = (self.head + self.len) & (cap - 1);
        let first = n.min(cap - at);
        fill(0, &mut self.b[at..at + first]);
        if first < n {
            fill(first, &mut self.b[..n - first]);
        }
        self.len += n;
    }

    pub fn push(&mut self, d: &[u8]) {
        self.push_with(d.len(), |o, s| s.copy_from_slice(&d[o..o + s.len()]));
    }

    pub fn get(&self, off: usize, n: usize) -> (&[u8], &[u8]) {
        if n == 0 {
            return (&[], &[]);
        }
        let cap = self.b.len();
        let at = (self.head + off) & (cap - 1);
        let first = n.min(cap - at);
        (&self.b[at..at + first], &self.b[..n - first])
    }

    pub fn consume(&mut self, n: usize) {
        self.len -= n;
        self.head = if self.len == 0 { 0 } else { (self.head + n) & (self.b.len() - 1) };
    }

    pub fn clear(&mut self) {
        self.b = Vec::new();
        self.head = 0;
        self.len = 0;
    }
}
