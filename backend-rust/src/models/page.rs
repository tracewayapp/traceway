//! Lists that are read a page at a time.

use serde::{Deserialize, Serialize};

use crate::error::{Result, err};

/// The page a list request asks for.
#[derive(Clone, Copy, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Page {
    page: u32,
    page_size: u32,
}

impl Page {
    pub const MAX_SIZE: u32 = 100;

    pub fn new(page: u32, page_size: u32) -> Self {
        Self { page, page_size }
    }

    /// The page a query string asks for, which is lenient: what makes no sense is the default.
    pub fn from_query(page: &str, page_size: &str) -> Self {
        let read = |text: &str, default| match text.parse() {
            Ok(0) | Err(_) => default,
            Ok(number) => number,
        };
        Self::new(read(page, 1), read(page_size, 25).min(Self::MAX_SIZE))
    }

    /// Refuses a page that no list has.
    pub fn check(self) -> Result<Self> {
        self.check_up_to(Self::MAX_SIZE)
    }

    pub fn check_up_to(self, size: u32) -> Result<Self> {
        if self.page == 0 || !(1..=size).contains(&self.page_size) {
            let message = format!("pagination needs a page from 1 and a pageSize from 1 to {size}");
            return Err(err(400, &message));
        }
        Ok(self)
    }

    pub fn number(self) -> u32 {
        self.page
    }

    pub fn size(self) -> usize {
        self.page_size as usize
    }

    pub fn offset(self) -> usize {
        (self.page as usize - 1) * self.size()
    }

    pub fn of(self, total: usize) -> Pagination {
        Pagination {
            page: self.page,
            page_size: self.page_size,
            total,
            total_pages: total.div_ceil(self.size()),
        }
    }
}

/// Where a page lies in its list.
#[derive(Clone, Copy, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Pagination {
    page: u32,
    page_size: u32,
    total: usize,
    pub total_pages: usize,
}

#[derive(Debug, Serialize)]
pub struct Paginated<T> {
    pub data: Vec<T>,
    pub pagination: Pagination,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_query_that_makes_no_sense_reads_the_first_page() {
        let page = |page, size| {
            let page = Page::from_query(page, size);
            (page.size(), page.offset())
        };
        assert_eq!(page("", ""), (25, 0));
        assert_eq!(page("3", "10"), (10, 20));
        assert_eq!(page("-1", "x"), (25, 0));
        assert_eq!(page("4294967295", "1000"), (100, 429_496_729_400));
    }

    #[test]
    fn a_page_outside_the_limits_is_refused() {
        assert!(Page::new(1, 100).check().is_ok());
        for (page, size) in [(0, 10), (1, 0), (1, 101)] {
            assert!(Page::new(page, size).check().is_err());
        }
        let last = Page::new(2, 10).of(11);
        assert_eq!((last.total, last.total_pages), (11, 2));
    }
}
