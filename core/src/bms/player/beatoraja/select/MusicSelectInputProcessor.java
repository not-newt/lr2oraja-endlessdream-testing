package bms.player.beatoraja.select;

import bms.player.beatoraja.*;
import bms.player.beatoraja.SystemSoundManager.SoundType;
import bms.player.beatoraja.input.BMSPlayerInputProcessor;
import bms.player.beatoraja.input.KeyCommand;
import bms.player.beatoraja.input.KeyBoardInputProcesseor.ControlKeys;
import bms.player.beatoraja.select.MusicSelectKeyProperty.MusicSelectKey;
import bms.player.beatoraja.select.bar.*;
import bms.player.beatoraja.skin.property.EventFactory.EventType;

import bms.player.beatoraja.modmenu.ImGuiNotify;
import bms.player.beatoraja.modmenu.SongManagerMenu;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;

import static bms.player.beatoraja.SystemSoundManager.SoundType.*;
import static bms.player.beatoraja.skin.SkinProperty.*;

import static bms.player.beatoraja.select.MusicSelectKeyProperty.MusicSelectKey.*;

/**
 * 選曲の入力処理用クラス
 *
 * @author exch
 */
public final class MusicSelectInputProcessor {

    /**
     * バー移動中のカウンタ
     */
    private long duration;
    /**
     * バーの移動方向
     */
    private int angle;

    private final int durationlow;
    private final int durationhigh;

    /**
     * バー移動中のカウンタ（アナログスクロール）
     */
    private int analogScrollBuffer = 0;
    private final int analogTicksPerScroll;


    boolean isOptionKeyPressed = false;
    boolean isOptionKeyReleased = false;

    // ノーツ表示時間変更のカウンタ
    private long timeChangeDuration;
    private int countChangeDuration;

    private final MusicSelector select;

    private static final String NOTIFICATION = "2-player mode options";
    /** 2-player mode: the player who holds START or SELECT, or -1. 0: 1P side, 1: 2P side */
    private int optionSide = -1;

    public MusicSelectInputProcessor(MusicSelector select) {
        this.select = select;

        durationlow = select.main.getConfig().getScrollDurationLow();
        durationhigh = select.main.getConfig().getScrollDurationHigh();
        analogTicksPerScroll = select.main.getConfig().getAnalogTicksPerScroll();
    }

    public void input() {
    	final MainController main = select.main;
        final BMSPlayerInputProcessor input = main.getInputProcessor();
        final PlayerResource resource = main.getPlayerResource();
        final PlayerConfig config = resource.getPlayerConfig();
        final BarRenderer bar = select.getBarRender();
        final BarManager barManager = select.getBarManager();
        final Bar current = select.getBarManager().getSelected();

        if (input.isControlKeyPressed(ControlKeys.NUM0)) {
            // 検索用ポップアップ表示。これ必要？
            Gdx.input.getTextInput(new Input.TextInputListener() {
                @Override
                public void input(String text) {
                    if (text.length() > 1) {
                    	barManager.addSearch(new SearchWordBar(select, text));
                    	barManager.updateBar(null);
                    }
                }

                @Override
                public void canceled() {
                }
            }, "Search", "", "Search bms title");
        }

        // KEYフィルターの切り替え
        if (input.isControlKeyPressed(ControlKeys.NUM1)) {
            select.executeEvent(EventType.mode);
        }
        // ソートの切り替え
        if (input.isControlKeyPressed(ControlKeys.NUM2)) {
            SongManagerMenu.forceDisableLastPlayedSort();
            select.executeEvent(EventType.sort);
        }
        // LNモードの切り替え
        // endless dream - switching ln disabled in-game
        // you can only change this in configuration
        // if (input.isControlKeyPressed(ControlKeys.NUM3)) {
        //     select.executeEvent(EventType.lnmode);
        // }

        final MusicSelectKeyProperty property = select.getKeyProperty();
        final boolean twoplayer = select.isTwoPlayer();
        final boolean detailKey = input.getControlKeyState(ControlKeys.NUM5);
        updateOptionSide(input, property, detailKey);
        // two players: the options, and the keys that change them, are those of the player who holds START or SELECT
        final int side = twoplayer ? select.getViewSide() : MusicSelectKeyProperty.ALL;
        final boolean start = twoplayer ? optionSide != -1 && input.startPressed(optionSide) : input.startPressed();
        final boolean selectKey = twoplayer ? optionSide != -1 && input.isSelectPressed(optionSide) : input.isSelectPressed();

        if(!start && !selectKey && !detailKey){
            //オプションキー入力なし
            isOptionKeyReleased = true;
            if(isOptionKeyPressed) {
                isOptionKeyPressed = false;
                select.play(OPTION_CLOSE);
            }
        }

        if (input.isControlKeyPressed(ControlKeys.NUM4)) {
            // change replay
            select.execute(MusicSelectCommand.NEXT_REPLAY);
        }
        if (start && !selectKey) {
            bar.resetInput();
            // show play option
            select.setPanelState(1);
            if(isOptionKeyReleased) {
                isOptionKeyPressed = true;
                isOptionKeyReleased = false;
                select.play(OPTION_OPEN);
            }
            if (property.isPressed(input, OPTION1_DOWN, true, side)) {
                select.executeEvent(EventType.option1p, 1);
            }
            if (property.isPressed(input, OPTION1_UP, true, side)) {
                select.executeEvent(EventType.option1p, -1);
            }
            if (property.isPressed(input, GAUGE_DOWN, true, side)) {
                select.executeEvent(EventType.gauge1p, 1);
            }
            if (property.isPressed(input, GAUGE_UP, true, side)) {
                select.executeEvent(EventType.gauge1p, -1);
            }
            if (!twoplayer) {
                // the DP options and those of the other side
                if (property.isPressed(input, OPTIONDP_DOWN, true)) {
                    select.executeEvent(EventType.optiondp, 1);
                }
                if (property.isPressed(input, OPTIONDP_UP, true)) {
                    select.executeEvent(EventType.optiondp, -1);
                }
                if (property.isPressed(input, OPTION2_DOWN, true)) {
                    select.executeEvent(EventType.option2p, 1);
                }
                if (property.isPressed(input, OPTION2_UP, true)) {
                    select.executeEvent(EventType.option2p, -1);
                }
            }
            if (property.isPressed(input, HSFIX_DOWN, true, side)) {
                select.executeEvent(EventType.hsfix, 1);
            }
            if (property.isPressed(input, HSFIX_UP, true, side)) {
                select.executeEvent(EventType.hsfix, -1);
            }

            // song bar scroll on mouse wheel
            int mov = -input.getScroll();
            input.resetScroll();

            analogScrollBuffer += property.getAnalogChange(input, TARGET_UP, side) - property.getAnalogChange(input, TARGET_DOWN, side);
            mov += analogScrollBuffer/analogTicksPerScroll;
            analogScrollBuffer %= analogTicksPerScroll;

            // song bar scroll
            if (property.isNonAnalogPressed(input, TARGET_UP, false, side) || input.getControlKeyState(ControlKeys.DOWN)) {
                long l = System.currentTimeMillis();
                if (duration == 0) {
                    mov = 1;
                    duration = l + durationlow;
                    angle = durationlow;
                }
                if (l > duration) {
                    duration = l + durationhigh;
                    mov = 1;
                    angle = durationhigh;
                }
            } else if (property.isNonAnalogPressed(input, TARGET_DOWN, false, side) ||  input.getControlKeyState(ControlKeys.UP)) {
                long l = System.currentTimeMillis();
                if (duration == 0) {
                    mov = -1;
                    duration = l + durationlow;
                    angle = -durationlow;
                }
                if (l > duration) {
                    duration = l + durationhigh;
                    mov = -1;
                    angle = -durationhigh;
                }
            } else {
                long l = System.currentTimeMillis();
                if (l > duration) {
                    duration = 0;
                }
            }

            while(mov > 0) {
            	select.executeEvent(EventType.target, -1);
                select.stop(SCRATCH);
                select.play(SCRATCH);
                mov--;
            }
            while(mov < 0) {
                select.executeEvent(EventType.target, 1);
                select.stop(SCRATCH);
                select.play(SCRATCH);
                mov++;
            }
        } else if (selectKey && !start) {
            bar.resetInput();
            // show assist option
            select.setPanelState(2);
            if(isOptionKeyReleased) {
                isOptionKeyPressed = true;
                isOptionKeyReleased = false;
                select.play(OPTION_OPEN);
            }
            final PlayerConfig assist = select.getPlayerConfig();
            if (property.isPressed(input, JUDGEWINDOW_UP, true, side)) {
                assist.setCustomJudge(!assist.isCustomJudge());
                select.play(OPTION_CHANGE);
            }
            if (property.isPressed(input, CONSTANT, true, side)) {
                config.setScrollMode(config.getScrollMode() == 1 ? 0 : 1);
                notifyShared("CONSTANT", config.getScrollMode() == 1);
                select.play(OPTION_CHANGE);
            }
            if (property.isPressed(input, JUDGEAREA, true, side)) {
                assist.setShowjudgearea(!assist.isShowjudgearea());
                select.play(OPTION_CHANGE);
            }
            if (property.isPressed(input, LEGACYNOTE, true, side)) {
                config.setLongnoteMode(config.getLongnoteMode() == 1 ? 0 : 1);
                notifyShared("LEGACY NOTE", config.getLongnoteMode() == 1);
                select.play(OPTION_CHANGE);
            }
            if (property.isPressed(input, MARKNOTE, true, side)) {
                assist.setMarkprocessednote(!assist.isMarkprocessednote());
                select.play(OPTION_CHANGE);
            }
            if (property.isPressed(input, BPMGUIDE, true, side)) {
                assist.setBpmguide(!assist.isBpmguide());
                select.play(OPTION_CHANGE);
            }
            if (property.isPressed(input, NOMINE, true, side)) {
                config.setMineMode(config.getMineMode() == 1 ? 0 : 1);
                notifyShared("NO MINE", config.getMineMode() == 1);
                select.play(OPTION_CHANGE);
            }
        } else if (detailKey || (start && selectKey)) {
            bar.resetInput();
            // show detail option
            select.setPanelState(3);
            if(isOptionKeyReleased) {
                isOptionKeyPressed = true;
                isOptionKeyReleased = false;
                select.play(OPTION_OPEN);
            }
            if (property.isPressed(input, BGA_DOWN, true, side)) {
            	select.executeEvent(EventType.bga);
            }
            if (property.isPressed(input, GAUGEAUTOSHIFT_DOWN, true, side)) {
            	select.executeEvent(EventType.gaugeautoshift);
            }
            if (property.isPressed(input, NOTESDISPLAYTIMING_DOWN, true, side)) {
                select.executeEvent(EventType.notesdisplaytiming, -1);
            }
            if (property.isPressed(input, DURATION_DOWN, false, side)) {
                long l = System.currentTimeMillis();
                if (timeChangeDuration == 0) {
                    timeChangeDuration = l + durationlow;
                	select.executeEvent(EventType.duration1p, -1);
                } else if (l > timeChangeDuration) {
                    countChangeDuration++;
                    timeChangeDuration = l + durationhigh;
                	select.executeEvent(EventType.duration1p, -1, countChangeDuration > 50 ? 10 : 0);
                }
            } else if (property.isPressed(input, DURATION_UP, false, side)) {
                long l = System.currentTimeMillis();
                if (timeChangeDuration == 0) {
                    timeChangeDuration = l + durationlow;
                	select.executeEvent(EventType.duration1p, 1);
                } else if (l > timeChangeDuration) {
                    countChangeDuration++;
                    timeChangeDuration = l + durationhigh;
                	select.executeEvent(EventType.duration1p, 1, countChangeDuration > 50 ? 10 : 0);
                }
            } else {
                timeChangeDuration = 0;
                countChangeDuration = 0;
            }
            if (property.isPressed(input, NOTESDISPLAYTIMING_UP, true, side)) {
                select.executeEvent(EventType.notesdisplaytiming);
            }
            if (property.isPressed(input, NOTESDISPLAYTIMING_AUTOADJUST, true, side)) {
                select.executeEvent(EventType.notesdisplaytimingautoadjust);
            }
        } else {
            bar.input();
            select.setPanelState(0);

            if (current instanceof FunctionBar &&
                (property.isPressed(input, PRACTICE, true) ||
                 property.isPressed(input, AUTO, true) ||
                 property.isPressed(input, REPLAY, true))) {
                select.selectSong(BMSPlayerMode.PLAY);
            }
            else if ((current instanceof SongBar || current instanceof TableBar ||
                      current instanceof HashBar) &&
                     (property.isPressed(input, PRACTICE, true) ||
                      property.isPressed(input, AUTO, true))) {
                select.execute(MusicSelectCommand.SHOW_CONTEXT_MENU);
            }
            else if (current instanceof SelectableBar) {
                if (property.isPressed(input, PLAY, true) || input.isControlKeyPressed(ControlKeys.RIGHT) || input.isControlKeyPressed(ControlKeys.ENTER)) {
                    // play
                    select.selectSong(BMSPlayerMode.PLAY);
                } else if (property.isPressed(input, PRACTICE, true)) {
                    // practice mode
                    select.selectSong(config.isEventMode() ? BMSPlayerMode.PLAY : BMSPlayerMode.PRACTICE);
                } else if (property.isPressed(input, AUTO, true)) {
                    // auto play
                    select.selectSong(config.isEventMode() ? BMSPlayerMode.PLAY : BMSPlayerMode.AUTOPLAY);
                } else if (property.isPressed(input, MusicSelectKey.REPLAY, true)) {
                    // replay
                    select.selectSong(config.isEventMode() ? BMSPlayerMode.PLAY : ((select.getSelectedReplay() >= 0) ? BMSPlayerMode.getReplayMode(select.getSelectedReplay()) : BMSPlayerMode.PLAY));
                }
                else if (property.isPressed(input, NEXT_REPLAY, true)) {
                    if (current instanceof FunctionBar) {
                        input.resetKeyChangedTime(1);
                        select.getBarManager().close();
					}
                    else {
                        // change replay
                        select.execute(MusicSelectCommand.NEXT_REPLAY);
                    }
                }
            } else if (current instanceof DirectoryBar dirbar) {
                if (property.isPressed(input, MusicSelectKey.FOLDER_OPEN, true) || input.isControlKeyPressed(ControlKeys.RIGHT) || input.isControlKeyPressed(ControlKeys.ENTER)) {
                    // open folder
                    if (select.getBarManager().updateBar(dirbar)) {
                        select.play(SoundType.FOLDER_OPEN);
                    }
                }
            }

            if (input.isControlKeyPressed(ControlKeys.NUM7)) {
                select.executeEvent(EventType.rival);
            }
            if (input.isControlKeyPressed(ControlKeys.NUM8)) {
                select.execute(MusicSelectCommand.SHOW_SONGS_ON_SAME_FOLDER);
            }
            if (input.isControlKeyPressed(ControlKeys.NUM9)) {
                select.executeEvent(EventType.open_document);
            }
            // close folder
            if (property.isPressed(input, MusicSelectKey.FOLDER_CLOSE, true) || input.isControlKeyPressed(ControlKeys.LEFT)) {
                input.resetKeyChangedTime(1);
                select.getBarManager().close();
            }

    		if(input.isActivated(KeyCommand.AUTOPLAY_FOLDER)) {
    			if(current instanceof DirectoryBar) {
    				select.selectSong(BMSPlayerMode.AUTOPLAY);
    			}
    		}
    		if(input.isActivated(KeyCommand.OPEN_IR)) {
                select.executeEvent(EventType.open_ir);
            }
    		if(input.isActivated(KeyCommand.ADD_FAVORITE_SONG)) {
                select.executeEvent(EventType.favorite_song);
    		}
    		if(input.isActivated(KeyCommand.ADD_FAVORITE_CHART)) {
                select.executeEvent(EventType.favorite_chart);
    		}

        }

        // song bar moved
        if (select.getBarManager().getSelected() != current) {
            select.selectedBarMoved();
        }
        select.timer.switchTimer(TIMER_SONGBAR_CHANGE, true);
        // update folder
		if(input.isActivated(KeyCommand.UPDATE_FOLDER)) {
            select.executeEvent(EventType.update_folder);
        }
        // open explorer with selected song
		if(input.isActivated(KeyCommand.OPEN_EXPLORER)) {
            select.executeEvent(EventType.open_with_explorer);
        }
        // copy song MD5 hash
        if(input.isActivated(KeyCommand.COPY_SONG_MD5_HASH)) {
            select.execute(MusicSelectCommand.COPY_MD5_HASH);
        }
        // copy song SHA256 hash
        if(input.isActivated(KeyCommand.COPY_SONG_SHA256_HASH)) {
            select.execute(MusicSelectCommand.COPY_SHA256_HASH);
        }

        if (input.isControlKeyPressed(ControlKeys.ESCAPE)) {
            boolean isTopLevel = select.getBarManager().getDirectory().isEmpty();
            if (isTopLevel) { select.main.exit(); }
            else { select.getBarManager().close(); }
        }
    }

    /**
     * 2-player mode: finds the player whose options are shown and changed. It is the one who pressed START or SELECT
     * first, until they release both. In the meantime the keys of the other one do nothing.
     */
    private void updateOptionSide(BMSPlayerInputProcessor input, MusicSelectKeyProperty property, boolean detailKey) {
        if (!select.isTwoPlayer()) {
            optionSide = -1;
            select.setViewSide(0);
            return;
        }
        final TwoPlayerMode mode = select.main.getTwoPlayerMode();
        // while no options are open, the select screen is that of the current profile, like its scores
        final int home = mode.isCurrentProfile(1) ? 1 : 0;
        final int previous = optionSide;
        if (optionSide != -1 && !isOptionKeyPressed(input, optionSide) && !detailKey) {
            optionSide = -1;
        }
        if (optionSide == -1) {
            if (isOptionKeyPressed(input, home) || detailKey) {
                optionSide = home;
            } else if (isOptionKeyPressed(input, 1 - home)) {
                optionSide = 1 - home;
            }
        }
        if (optionSide != -1) {
            // a START that belongs to both players, or the key 5: the player who then presses a key
            if ((detailKey || input.isSharedStartSelectPressed()) && !property.isAnyPressed(input, optionSide)
                    && property.isAnyPressed(input, 1 - optionSide)) {
                optionSide = 1 - optionSide;
            }
            property.resetPressed(input, 1 - optionSide);
            if (optionSide != previous) {
                ImGuiNotify.replace(NOTIFICATION, String.format("%dP %s   options", optionSide + 1, mode.getPlayerName(optionSide)));
            }
        }
        select.setViewSide(optionSide != -1 ? optionSide : home);
    }

    private static boolean isOptionKeyPressed(BMSPlayerInputProcessor input, int side) {
        return input.startPressed(side) || input.isSelectPressed(side);
    }

    /** 2-player mode: these options change the chart, which both players have */
    private void notifyShared(String option, boolean on) {
        if (select.isTwoPlayer()) {
            ImGuiNotify.replace(NOTIFICATION, String.format("%s %s for both players", option, on ? "on" : "off"));
        }
    }
}
