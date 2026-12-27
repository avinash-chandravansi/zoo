// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.

use libc::*;
use libc::{c_char, c_int};
use std::mem;
use std::thread;
use std::{io::Write};
use uinput_sys::*;

use std::sync::mpsc::{ channel, Sender};
use std::sync::Mutex;
use once_cell::sync::Lazy;

use log::info;

const FF_MAX: u16 = 0x7f;

const TOUCH_PATH: &'static str = "/data/data/io.twoyi/rootfs/dev/input/touch";
const TOUCH_DEVICE_NAME: &'static str = "vtouch";
const TOUCH_DEVICE_UNIQUE_ID: &'static str = "<vtouch 0>";

const KEY_DEVICE_NAME: &'static str = "vkey";
const KEY_DEVICE_UNIQUE_ID: &'static str = "<keyboard 0>";
const KEY_PATH: &'static str = "/data/data/io.twoyi/rootfs/dev/input/key0";

#[repr(C)]
#[derive(Clone, Copy)]
struct device_info {
    name: [c_char; 80],
    driver_version: c_int,
    id: input_id,
    physical_location: [c_char; 80],
    unique_id: [c_char; 80],
    key_bitmask: [u8; (KEY_MAX as usize + 1) / 8],
    abs_bitmask: [u8; (ABS_MAX as usize + 1) / 8],
    rel_bitmask: [u8; (REL_MAX as usize + 1) / 8],
    sw_bitmask: [u8; (SW_MAX as usize + 1) / 8],
    led_bitmask: [u8; (LED_MAX as usize + 1) / 8],
    ff_bitmask: [u8; (FF_MAX as usize + 1) / 8],
    prop_bitmask: [u8; (INPUT_PROP_MAX as usize + 1) / 8],
    abs_max: [u32; ABS_CNT as usize],
    abs_min: [u32; ABS_CNT as usize],
}

unsafe fn any_as_u8_slice<T: Sized>(p: &T) -> &[u8] {
    ::std::slice::from_raw_parts((p as *const T) as *const u8, ::std::mem::size_of::<T>())
}

fn copy_to_cstr<const COUNT: usize>(data: &str, arr: &mut [u8; COUNT]) {
    let cstr = std::ffi::CString::new(data).expect("create cstring failed");
    let bytes = cstr.as_bytes_with_nul();
    let mut len = bytes.len();
    if len >= COUNT {
        len = COUNT;
    }
    arr[..len].copy_from_slice(bytes);
}

const MAX_POINTERS: usize = 5;

static INPUT_SENDER: Lazy<Mutex<Option<Sender<input_event>>>> = Lazy::new(|| { Mutex::new(None)});
static KEY_SENDER: Lazy<Mutex<Option<Sender<input_event>>>> = Lazy::new(|| { Mutex::new(None)});

pub fn start_input_system(width: i32, height: i32) {
    thread::spawn(move || {
        touch_server(width, height);
    });
    thread::spawn(|| {
        key_server();
    });
}

pub fn input_event_write(
    tx: &std::sync::mpsc::Sender<input_event>,
    kind: i32,
    code: i32,
    val: i32,
) {
    let mut tp = libc::timespec { tv_sec:0, tv_nsec: 0 };
    let _ = unsafe { clock_gettime(CLOCK_MONOTONIC, &mut tp) };
    let tv = timeval {
        tv_sec: tp.tv_sec,
        tv_usec: tp.tv_nsec / 1000
    };

    let ev = input_event {
        kind: kind as u16,
        code: code as u16,
        value: val,
        time: tv,
    };
    let _ = tx.send(ev);
}

pub fn handle_touch(action:i32,index:usize,points:&[(i32,f32,f32,f32)]) {
    static SLOTS: Lazy<Mutex<[Option<i32>; MAX_POINTERS]>> = Lazy::new(||Mutex::new([None;MAX_POINTERS]));
    let sender=INPUT_SENDER.lock().unwrap();
    let tx=match sender.as_ref(){Some(t)=>t,None=>return};
    let mut slots=SLOTS.lock().unwrap();
    let position=|slot:usize,p:&(i32,f32,f32,f32)| {
        input_event_write(tx,EV_ABS,ABS_MT_SLOT,slot as i32);
        input_event_write(tx,EV_ABS,ABS_MT_POSITION_X,p.1 as i32);
        input_event_write(tx,EV_ABS,ABS_MT_POSITION_Y,p.2 as i32);
        input_event_write(tx,EV_ABS,ABS_MT_PRESSURE,(p.3.clamp(0.0,1.0)*80.0) as i32);
    };
    match action {
        0|5=>if let Some(p)=points.get(index) {
            if let Some(slot)=slots.iter().position(|v|v.is_none()) {
                slots[slot]=Some(p.0);
                input_event_write(tx,EV_ABS,ABS_MT_SLOT,slot as i32);
                input_event_write(tx,EV_ABS,ABS_MT_TRACKING_ID,p.0+1);
                position(slot,p);
                input_event_write(tx,EV_KEY,BTN_TOUCH,1);
                input_event_write(tx,EV_KEY,BTN_TOOL_FINGER,1);
            }
        },
        2=>for (slot,id) in slots.iter().enumerate(){
            if let Some(p)=points.iter().find(|p|Some(p.0)==*id){position(slot,p);}
        },
        1|3|6=>{
            let id=points.get(index).map(|p|p.0);
            for (slot,value) in slots.iter_mut().enumerate(){
                if value.is_some()&&(action==1||action==3||*value==id){
                    input_event_write(tx,EV_ABS,ABS_MT_SLOT,slot as i32);
                    input_event_write(tx,EV_ABS,ABS_MT_TRACKING_ID,-1);
                    *value=None;
                }
            }
            if slots.iter().all(|v|v.is_none()){
                input_event_write(tx,EV_KEY,BTN_TOUCH,0);
                input_event_write(tx,EV_KEY,BTN_TOOL_FINGER,0);
            }
        },
        _=>return,
    }
    input_event_write(tx,EV_SYN,SYN_REPORT,0);
}

fn generate_touch_device(width: i32, height: i32) -> device_info {
    let iid = input_id {
        product: 0x1,
        version: 0,
        vendor: 0,
        bustype: 0,
    };

    let mut info = device_info {
        name: unsafe { mem::zeroed() },
        driver_version: 0x1,
        id: iid,
        physical_location: unsafe { mem::zeroed() },
        unique_id: unsafe { mem::zeroed() },
        key_bitmask: unsafe { mem::zeroed() },
        abs_bitmask: unsafe { mem::zeroed() },
        rel_bitmask: unsafe { mem::zeroed() },
        sw_bitmask: unsafe { mem::zeroed() },
        led_bitmask: unsafe { mem::zeroed() },
        ff_bitmask: unsafe { mem::zeroed() },
        prop_bitmask: unsafe { mem::zeroed() },
        abs_max: unsafe { mem::zeroed() },
        abs_min: unsafe { mem::zeroed() },
    };

    copy_to_cstr(TOUCH_DEVICE_NAME, &mut info.name);
    copy_to_cstr(TOUCH_PATH, &mut info.physical_location);
    copy_to_cstr(TOUCH_DEVICE_UNIQUE_ID, &mut info.unique_id);

    info.prop_bitmask[0] = INPUT_PROP_BUTTONPAD as u8;

    info.abs_bitmask[ABS_RZ as usize] = 0x80;
    info.abs_bitmask[ABS_THROTTLE as usize] = 0x60;
    info.abs_bitmask[ABS_RUDDER as usize] = 0x2;

    info.abs_min[ABS_MT_POSITION_X as usize] = 0;
    info.abs_max[ABS_MT_POSITION_X as usize] = width as u32;

    info.abs_min[ABS_MT_POSITION_Y as usize] = 0;
    info.abs_max[ABS_MT_POSITION_Y as usize] = height as u32;

    info.abs_min[ABS_MT_TOUCH_MAJOR as usize] = 0;
    info.abs_min[ABS_MT_TOUCH_MINOR as usize] = 15;

    info.abs_min[ABS_MT_SLOT as usize] = 4;
    info.abs_min[ABS_MT_PRESSURE as usize] = 0;
    info.abs_max[ABS_MT_PRESSURE as usize] = 80;

    info
}

fn touch_server(width: i32, height: i32) {
    let device = generate_touch_device(width, height);
    let _ = std::fs::remove_file(TOUCH_PATH);
    let listener = unix_socket::UnixListener::bind(TOUCH_PATH).unwrap();
    for stream in listener.incoming() {
        match stream {
            Ok(mut stream) => {
                info!("touch client connected!");

                let _ = stream.write_all(unsafe { any_as_u8_slice(&device) });

                let (tx, rx) = channel::<input_event>();
                *INPUT_SENDER.lock().unwrap() = Some(tx);

                thread::spawn(move || { while let Ok(ev) = rx.recv() { let data = unsafe { any_as_u8_slice(&ev) }; if stream.write_all(data).is_err() { break; } } });
            }
            Err(_) => {
                info!("touch server error happened!");
                break;
            }
        }
    }

    info!("drop listener!");
}

fn generate_key_device() -> device_info {
    let mut info: device_info = unsafe { std::mem::MaybeUninit::zeroed().assume_init() };

    info.driver_version = 0x1;
    info.id.product = 0x1;

    copy_to_cstr(KEY_DEVICE_NAME, &mut info.name);
    copy_to_cstr(KEY_PATH, &mut info.physical_location);
    copy_to_cstr(KEY_DEVICE_UNIQUE_ID, &mut info.unique_id);

    info.key_bitmask[14] = 0x1C;

    info
}

pub fn send_key_code(_keycode: i32) {
    if let Some(ref tx) = *KEY_SENDER.lock().unwrap() {
        input_event_write(tx, EV_KEY, KEY_BACK, 1);
        input_event_write(tx, EV_SYN, SYN_REPORT, SYN_REPORT);
        input_event_write(tx, EV_KEY, KEY_BACK, 0);
        input_event_write(tx, EV_SYN, SYN_REPORT, 0);
    }
}

fn key_server() {
    let device = generate_key_device();
    let _ = std::fs::remove_file(KEY_PATH);
    let listener = unix_socket::UnixListener::bind(KEY_PATH).unwrap();
    for stream in listener.incoming() {
        match stream {
            Ok(mut stream) => {
                info!("key client connected!");

                let _ = stream.write_all(unsafe { any_as_u8_slice(&device) });

                let (tx, rx) = channel::<input_event>();
                *KEY_SENDER.lock().unwrap() = Some(tx);

                thread::spawn(move || { while let Ok(ev) = rx.recv() { let data = unsafe { any_as_u8_slice(&ev) }; if stream.write_all(data).is_err() { break; } } });
            }
            Err(_) => {
                info!("key server error happened!");
                break;
            }
        }
    }
}
